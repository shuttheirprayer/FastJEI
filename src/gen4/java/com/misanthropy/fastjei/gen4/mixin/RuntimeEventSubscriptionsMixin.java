package com.misanthropy.fastjei.gen4.mixin;

import mezz.jei.common.Internal;
import mezz.jei.forge.events.RuntimeEventSubscriptions;
import net.minecraftforge.eventbus.api.Event;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.ModifyVariable;

import java.util.function.Consumer;

@Mixin(value = RuntimeEventSubscriptions.class, remap = false)
public abstract class RuntimeEventSubscriptionsMixin {

	@ModifyVariable(method = "register", at = @At("HEAD"), argsOnly = true)
	private <T extends Event> Consumer<T> fastjei$waitForRuntime(Consumer<T> listener) {
		return event -> {
			if (Internal.getOptionalJeiRuntime().isPresent()) {
				listener.accept(event);
			}
		};
	}
}
