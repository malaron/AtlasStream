package com.malaron.atlasstream.client.mixin;

import com.malaron.atlasstream.AtlasStream;
import com.malaron.atlasstream.client.atlas.AtlasRuntimeState;
import com.malaron.atlasstream.client.atlas.VirtualAtlasFlag;
import com.malaron.atlasstream.client.atlas.VirtualAtlasPolicy;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.buffers.GpuBufferSlice;
import com.mojang.renderpearl.api.textures.GpuTextureView;

import it.unimi.dsi.fastutil.ints.Int2ObjectOpenHashMap;

import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfo;

@Mixin(TextureAtlas.class)
public abstract class TextureAtlasVirtualMixin implements VirtualAtlasFlag {
	@Shadow @Final private Identifier location;
	@Shadow @Final private int maxSupportedTextureSize;
	@Shadow private int width;
	@Shadow private int height;
	@Shadow private int maxMipLevel;
	@Shadow private int mipLevelCount;
	@Shadow private GpuTextureView[] mipViews;
	@Shadow protected abstract void releaseTextures();

	@Unique private boolean atlasStream$virtual;
	@Unique private static final boolean atlasStream$cpuAnimations =
		Boolean.getBoolean("atlasstream.virtualCpuAnimation");

	@Override
	public boolean atlasStream$isVirtual() {
		return atlasStream$virtual;
	}

	@Inject(method = "upload", at = @At("HEAD"))
	private void atlasStream$chooseVirtual(SpriteLoader.Preparations preparations, CallbackInfo callback) {
		atlasStream$virtual = VirtualAtlasPolicy.shouldVirtualize(
			location,
			preparations.width(),
			preparations.height(),
			maxSupportedTextureSize
		);
		if (atlasStream$virtual) {
			AtlasRuntimeState.armVirtualRebuild();
		}
	}

	@WrapOperation(
		method = "upload",
		at = @At(value = "INVOKE", target = "Lnet/minecraft/client/renderer/texture/TextureAtlasSprite;createAnimationState(Lcom/mojang/renderpearl/api/buffers/GpuBufferSlice;I)Lnet/minecraft/client/renderer/texture/SpriteContents$AnimationState;")
	)
	private SpriteContents.AnimationState atlasStream$createVirtualAnimationState(
		TextureAtlasSprite sprite, GpuBufferSlice ubo, int uboSize, Operation<SpriteContents.AnimationState> original
	) {
		if (!atlasStream$virtual || !atlasStream$cpuAnimations) {
			return original.call(sprite, ubo, uboSize);
		}
		SpriteContents contents = sprite.contents();
		SpriteContents.AnimatedTexture animation = ((SpriteContentsAccessor) contents).atlasStream$getAnimatedTexture();
		if (animation == null) {
			return null;
		}
		return contents.new AnimationState(animation, new Int2ObjectOpenHashMap<>(), new GpuBufferSlice[0]);
	}

	@Inject(method = "upload", at = @At("TAIL"))
	private void atlasStream$reportVirtualAnimationMemory(SpriteLoader.Preparations preparations, CallbackInfo callback) {
		if (!atlasStream$virtual) {
			return;
		}
		var states = ((TextureAtlasAccessor) this).atlasStream$getAnimatedTextureStates();
		int frames = 0;
		long bytes = 0;
		for (var state : states) {
			for (GpuTextureView view : ((SpriteAnimationStateAccessor) state).atlasStream$getFrameTextures().values()) {
				var texture = view.texture();
				for (int level = 0; level < texture.getMipLevels(); level++) {
					bytes += (long) texture.getWidth(level) * texture.getHeight(level) * 4;
				}
				frames++;
			}
		}
		AtlasStream.LOGGER.info(
			"Virtual block atlas animation frames: {} states, {} GPU textures, estimated {} MiB (CPU-only experiment: {})",
			states.size(), frames, bytes / (1024 * 1024), atlasStream$cpuAnimations
		);
	}

	// A virtual atlas keeps the stitched size for sprite coordinates but only holds a placeholder texture.
	@Inject(method = "createTexture", at = @At("HEAD"), cancellable = true)
	private void atlasStream$createPlaceholder(int newWidth, int newHeight, int newMipLevel, CallbackInfo callback) {
		if (!atlasStream$virtual) {
			return;
		}
		AtlasStream.LOGGER.info(
			"Created virtual {}x{}x{} {}-atlas; no full-size GPU texture is allocated",
			newWidth,
			newHeight,
			newMipLevel,
			location
		);
		releaseTextures();
		var device = RenderSystem.getDevice();
		var placeholder = device.createTexture(location::toString, 15, GpuFormat.RGBA8_UNORM, 1, 1, 1, 1);
		var accessor = (AbstractTextureAccessor) (Object) this;
		accessor.atlasStream$setTexture(placeholder);
		accessor.atlasStream$setTextureView(device.createTextureView(placeholder));
		// Until the reduced atlas is built the placeholder is all terrain samples; give it a neutral color instead
		// of whatever the driver leaves in uninitialized memory.
		try (var fill = new com.mojang.blaze3d.platform.NativeImage(1, 1, false)) {
			fill.setPixel(0, 0, 0xFF6E7F66);
			var encoder = device.createCommandEncoder();
			encoder.writeToTexture(placeholder, fill);
			encoder.submit();
		}
		width = newWidth;
		height = newHeight;
		maxMipLevel = newMipLevel;
		mipLevelCount = newMipLevel + 1;
		mipViews = new GpuTextureView[0];
		callback.cancel();
	}

	@Inject(method = "uploadInitialContents", at = @At("HEAD"), cancellable = true)
	private void atlasStream$skipInitialContents(CallbackInfo callback) {
		if (atlasStream$virtual) {
			callback.cancel();
		}
	}

	@Inject(method = "uploadAnimationFrames", at = @At("HEAD"), cancellable = true)
	private void atlasStream$skipVirtualAnimationUpload(CallbackInfo callback) {
		if (atlasStream$virtual) {
			callback.cancel();
		}
	}
}
