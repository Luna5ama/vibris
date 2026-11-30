package dev.vibris.mod.mixin.minecraft;

import dev.vibris.mod.IrisVibrisLifecycle;
import net.minecraft.client.gui.components.toasts.ToastManager;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(ToastManager.class)
public abstract class MixinJobToasts {
	@Inject(method = "render", at = @At("HEAD"), cancellable = true, require = 1, expect = 1)
	private void vibris$suppressToasts(CallbackInfo ci) {
		if (IrisVibrisLifecycle.suppressJobHud()) ci.cancel();
	}
}
