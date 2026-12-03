package com.misanthropy.fastjei.gen3;

import com.misanthropy.fastjei.FastJeiConfig;
import com.misanthropy.fastjei.Fastjei;
import com.misanthropy.fastjei.TooltipWarmup;
import com.misanthropy.fastjei.WorkerPool;
import mezz.jei.api.search.ISearchStorage;
import mezz.jei.api.search.ISearchStorageBuilder;
import mezz.jei.common.search.PrefixInfo;
import mezz.jei.common.search.PrefixedSearchable;
import mezz.jei.gui.ingredients.IListElement;
import mezz.jei.gui.ingredients.IListElementInfo;

import java.lang.reflect.Method;
import java.util.AbstractMap;
import java.util.ArrayList;
import java.util.Collection;
import java.util.Collections;
import java.util.List;
import java.util.Map;
import java.util.concurrent.ExecutionException;
import java.util.function.Consumer;
import java.util.stream.IntStream;

public final class SearchIndexBuilder {
	private SearchIndexBuilder() {}

	private static final String TOOLTIP_PREFIX_ID = "tooltip";
	private static final int SLICE_START = 256;
	private static final int SLICE_MIN = 32;
	private static final int SLICE_MAX = 8192;
	private static final long SLICE_TARGET_NANOS = 8_000_000L;

	private static final Method GET_MODE;

	static {
		try {
			GET_MODE = PrefixInfo.class.getMethod("getMode");
		} catch (NoSuchMethodException e) {
			throw new IllegalStateException("[FastJEI] PrefixInfo.getMode is missing in this JEI build", e);
		}
	}

	public static List<PrefixedSearchable<IListElementInfo<?>, IListElement<?>>> build(
			List<PrefixInfo<IListElementInfo<?>, IListElement<?>>> prefixInfos,
			Collection<IListElementInfo<?>> infos,
			boolean parallel
	) {
		long start = System.nanoTime();

		int count = prefixInfos.size();
		List<ISearchStorageBuilder<IListElement<?>>> builders = new ArrayList<>(count);
		for (PrefixInfo<IListElementInfo<?>, IListElement<?>> prefixInfo : prefixInfos) {
			builders.add(prefixInfo.createStorageBuilder());
		}

		boolean parallelTooltips = parallel && FastJeiConfig.PARALLEL_TOOLTIPS && Fastjei.concurrentSafetySetsInstalled
				&& prefixInfos.stream().anyMatch(SearchIndexBuilder::isTooltipPrefix);
		if (parallelTooltips) {
			TooltipWarmup.run();
		}
		ISearchStorage<IListElement<?>>[] storages = newStorageArray(count);

		if (parallel) {
			try {
				WorkerPool.get().submit(() ->
						IntStream.range(0, count).parallel().forEach(i ->
								storages[i] = buildOne(prefixInfos.get(i), builders.get(i), infos, parallelTooltips)
						)
				).get();
			} catch (InterruptedException e) {
				Thread.currentThread().interrupt();
				throw new RuntimeException("[FastJEI] Is interrupted while building JEI search index..", e);
			} catch (ExecutionException e) {
				Fastjei.LOGGER.error("[FastJEI] Parallel search index build failed - rebuilding..", e.getCause());
				for (int i = 0; i < count; i++) {
					if (storages[i] == null) {
						PrefixInfo<IListElementInfo<?>, IListElement<?>> prefixInfo = prefixInfos.get(i);
						storages[i] = buildOne(prefixInfo, prefixInfo.createStorageBuilder(), infos, false);
					}
				}
			}
		} else {
			for (int i = 0; i < count; i++) {
				storages[i] = buildOne(prefixInfos.get(i), builders.get(i), infos, false);
			}
		}

		List<PrefixedSearchable<IListElementInfo<?>, IListElement<?>>> searchables = new ArrayList<>(count);
		for (int i = 0; i < count; i++) {
			searchables.add(new PrefixedSearchable<>(storages[i], prefixInfos.get(i)));
		}

		if (FastJeiConfig.TIMINGS) {
			Fastjei.LOGGER.info(
					"[FastJEI] Built search indexes for {} ingredients x {} prefixes in {} ms (parallel: {}, parallel tooltips: {})",
					infos.size(),
					count,
					(System.nanoTime() - start) / 1_000_000,
					parallel,
					parallelTooltips
			);
		}
		return searchables;
	}

	public static List<PrefixedSearchable<IListElementInfo<?>, IListElement<?>>> buildSliced(
			List<PrefixInfo<IListElementInfo<?>, IListElement<?>>> prefixInfos,
			Collection<IListElementInfo<?>> infos,
			Consumer<Runnable> onRenderThread
	) {
		long start = System.nanoTime();
		int count = prefixInfos.size();
		List<IListElementInfo<?>> list = new ArrayList<>(infos);
		int n = list.size();
		boolean parallelTooltips = FastJeiConfig.PARALLEL_TOOLTIPS && Fastjei.concurrentSafetySetsInstalled;
		@SuppressWarnings("unchecked")
		Collection<String>[][] strings = new Collection[count][];
		int[] slice = {SLICE_START};
		int slices = 0;
		boolean[] warmed = {false};
		for (int p = 0; p < count; p++) {
			PrefixInfo<IListElementInfo<?>, IListElement<?>> prefixInfo = prefixInfos.get(p);
			if (isDisabled(prefixInfo)) {
				continue;
			}
			Collection<String>[] out = strings[p] = newStringsArray(n);
			boolean tooltips = parallelTooltips && isTooltipPrefix(prefixInfo);
			for (int from = 0; from < n; ) {
				int lo = from;
				int hi = Math.min(n, from + slice[0]);
				onRenderThread.accept(() -> {
					long t0 = System.nanoTime();
					if (tooltips) {
						if (!warmed[0]) {
							TooltipWarmup.run();
							warmed[0] = true;
						}
						try {
							WorkerPool.get().submit(() -> IntStream.range(lo, hi).parallel().forEach(i -> out[i] = safeGetStrings(prefixInfo, list.get(i)))).get();
						} catch (InterruptedException e) {
							Thread.currentThread().interrupt();
							throw new RuntimeException("[FastJEI] Is interrupted while building JEI search index..", e);
						} catch (ExecutionException e) {
							Fastjei.LOGGER.error("[FastJEI] Parallel search index slice failed - rebuilding it..", e.getCause());
							for (int i = lo; i < hi; i++) {
								if (out[i] == null) {
									out[i] = safeGetStrings(prefixInfo, list.get(i));
								}
							}
						}
					} else {
						for (int i = lo; i < hi; i++) {
							out[i] = safeGetStrings(prefixInfo, list.get(i));
						}
					}
					long took = Math.max(1L, System.nanoTime() - t0);
					slice[0] = (int) Math.max(SLICE_MIN, Math.min(SLICE_MAX, (long) (hi - lo) * SLICE_TARGET_NANOS / took));
				});
				slices++;
				from = hi;
			}
		}
		List<PrefixedSearchable<IListElementInfo<?>, IListElement<?>>> searchables = new ArrayList<>(count);
		long puts = 0;
		for (int p = 0; p < count; p++) {
			PrefixInfo<IListElementInfo<?>, IListElement<?>> prefixInfo = prefixInfos.get(p);
			ISearchStorageBuilder<IListElement<?>> builder = prefixInfo.createStorageBuilder();
			Collection<String>[] out = strings[p];
			if (out != null) {
				for (int i = 0; i < n; i++) {
					IListElement<?> element = list.get(i).getElement();
					for (String string : out[i]) {
						if (!string.trim().isEmpty()) {
							puts++;
						}
						putIfNotBlank(builder, string, element);
					}
				}
			}
			searchables.add(new PrefixedSearchable<>(builder.build(), prefixInfo));
		}
		if (FastJeiConfig.TIMINGS) {
			Fastjei.LOGGER.info(
					"[FastJEI] Built search indexes for {} ingredients x {} prefixes in {} ms in {} render thread slices, {} entries (parallel tooltips: {})",
					n, count, (System.nanoTime() - start) / 1_000_000, slices, puts, parallelTooltips
			);
		}
		return searchables;
	}

	@SuppressWarnings("unchecked")
	private static Collection<String>[] newStringsArray(int size) {
		return new Collection[size];
	}

	private static boolean isTooltipPrefix(PrefixInfo<IListElementInfo<?>, IListElement<?>> prefixInfo) {
		return prefixInfo.toString().contains(TOOLTIP_PREFIX_ID);
	}

	private static boolean isDisabled(PrefixInfo<IListElementInfo<?>, IListElement<?>> prefixInfo) {
		try {
			return "DISABLED".equals(((Enum<?>) GET_MODE.invoke(prefixInfo)).name());
		} catch (ReflectiveOperationException e) {
			throw new IllegalStateException("[FastJEI] Could not read the search mode of " + prefixInfo, e);
		}
	}

	@SuppressWarnings("unchecked")
	private static ISearchStorage<IListElement<?>>[] newStorageArray(int size) {
		return new ISearchStorage[size];
	}

	private static ISearchStorage<IListElement<?>> buildOne(
			PrefixInfo<IListElementInfo<?>, IListElement<?>> prefixInfo,
			ISearchStorageBuilder<IListElement<?>> builder,
			Collection<IListElementInfo<?>> infos,
			boolean parallelTooltips
	) {
		if (!isDisabled(prefixInfo)) {
			if (parallelTooltips && isTooltipPrefix(prefixInfo)) {
				fillTokenizedInParallel(prefixInfo, builder, infos);
			} else {
				fillSequentially(prefixInfo, builder, infos);
			}
		}
		return builder.build();
	}

	private static void fillSequentially(
			PrefixInfo<IListElementInfo<?>, IListElement<?>> prefixInfo,
			ISearchStorageBuilder<IListElement<?>> builder,
			Collection<IListElementInfo<?>> infos
	) {
		for (IListElementInfo<?> info : infos) {
			IListElement<?> element = info.getElement();
			for (String string : safeGetStrings(prefixInfo, info)) {
				putIfNotBlank(builder, string, element);
			}
		}
	}

	private static void fillTokenizedInParallel(
			PrefixInfo<IListElementInfo<?>, IListElement<?>> prefixInfo,
			ISearchStorageBuilder<IListElement<?>> builder,
			Collection<IListElementInfo<?>> infos
	) {
		List<Map.Entry<IListElement<?>, Collection<String>>> tokenized = infos.parallelStream()
				.<Map.Entry<IListElement<?>, Collection<String>>>map(info -> new AbstractMap.SimpleImmutableEntry<>(
						info.getElement(),
						safeGetStrings(prefixInfo, info)
				))
				.toList();
		for (Map.Entry<IListElement<?>, Collection<String>> entry : tokenized) {
			IListElement<?> element = entry.getKey();
			for (String string : entry.getValue()) {
				putIfNotBlank(builder, string, element);
			}
		}
	}

	private static Collection<String> safeGetStrings(
			PrefixInfo<IListElementInfo<?>, IListElement<?>> prefixInfo,
			IListElementInfo<?> info
	) {
		try {
			return prefixInfo.getStrings(info);
		} catch (Throwable t) {
			Fastjei.LOGGER.debug("[FastJEI] getStrings failed for an ingredient, skipping it for this search prefix: {}", t.toString());
			return Collections.emptyList();
		}
	}

	private static void putIfNotBlank(ISearchStorageBuilder<IListElement<?>> builder, String string, IListElement<?> element) {
		String trimmed = string.trim();
		if (!trimmed.isEmpty()) {
			builder.put(trimmed, element);
		}
	}
}
