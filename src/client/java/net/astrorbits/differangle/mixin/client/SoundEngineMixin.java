package net.astrorbits.differangle.mixin.client;

import net.astrorbits.differangle.client.DifferangleClient;
import net.minecraft.client.sounds.SoundEngine;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(SoundEngine.class)
abstract class SoundEngineMixin {
    @Inject(method = "reload", at = @At(value = "INVOKE", target = "Lnet/minecraft/client/sounds/SoundEngine;destroy()V"))
    private void differangle$releaseMediaAudio(CallbackInfo ci) {
        // WaterMedia needs its original OpenAL context to stop the decoder and release its audio.
        DifferangleClient.Companion.getRuntime().beforeSoundReload();
    }
}
