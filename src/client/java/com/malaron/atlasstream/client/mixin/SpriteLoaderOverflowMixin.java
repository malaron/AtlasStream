package com.malaron.atlasstream.client.mixin;

import java.util.List;
import java.util.concurrent.CompletableFuture;
import java.util.concurrent.Executor;

import com.llamalad7.mixinextras.injector.wrapoperation.Operation;
import com.llamalad7.mixinextras.injector.wrapoperation.WrapOperation;
import com.llamalad7.mixinextras.sugar.Local;

import com.malaron.atlasstream.AtlasStream;
import com.malaron.atlasstream.client.atlas.DownscalableSprite;
import com.malaron.atlasstream.client.atlas.SpriteFootprint;
import com.malaron.atlasstream.client.atlas.VirtualAtlasPolicy;

import net.minecraft.client.Minecraft;
import net.minecraft.client.Options;
import net.minecraft.client.TextureFilteringMethod;
import net.minecraft.client.renderer.texture.SpriteContents;
import net.minecraft.client.renderer.texture.SpriteLoader;
import net.minecraft.client.renderer.texture.Stitcher;
import net.minecraft.client.renderer.texture.StitcherException;
import net.minecraft.client.renderer.texture.TextureAtlas;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.metadata.MetadataSectionType;
import net.minecraft.server.packs.resources.ResourceManager;
import net.minecraft.util.Mth;

import org.spongepowered.asm.mixin.Final;
import org.spongepowered.asm.mixin.Mixin;
import org.spongepowered.asm.mixin.Mutable;
import org.spongepowered.asm.mixin.Shadow;
import org.spongepowered.asm.mixin.Unique;
import org.spongepowered.asm.mixin.injection.At;
import org.spongepowered.asm.mixin.injection.Inject;
import org.spongepowered.asm.mixin.injection.callback.CallbackInfoReturnable;

/**
 * Vanilla refuses to stitch an atlas larger than the GPU's texture limit, which stops big packs before this mod
 * can shrink anything. The block atlas is stitched against a larger virtual limit instead (it is never allocated
 * as a GPU texture, see TextureAtlasVirtualMixin). Only when even that is too small, or for other atlases, are
 * the large sprites reduced by the smallest power of two that fits.
 */
@Mixin(SpriteLoader.class)
public abstract class SpriteLoaderOverflowMixin {
	@Unique private static final int MAX_DIVISOR = 32;

	@Shadow @Final private Identifier location;
	@Shadow @Final @Mutable private int maxSupportedTextureSize;

	@Unique private long atlasStream$loadStartNanos;
	@Unique private long atlasStream$stitchStartNanos;

	@Inject(method = "loadAndStitch", at = @At("HEAD"))
	private void atlasStream$startLoadTiming(
		ResourceManager manager,
		Identifier atlasInfoLocation,
		int maxMipmapLevels,
		Executor executor,
		java.util.Set<MetadataSectionType<?>> additionalMetadata,
		CallbackInfoReturnable<java.util.concurrent.CompletableFuture<SpriteLoader.Preparations>> callback
	) {
		if (TextureAtlas.LOCATION_BLOCKS.equals(location)) {
			atlasStream$loadStartNanos = System.nanoTime();
			AtlasStream.LOGGER.info("Block atlas sprite loading started");
		}
	}

	@Inject(method = "stitch", at = @At("HEAD"))
	private void atlasStream$fitOversizedAtlas(
		List<SpriteContents> sprites,
		int maxMipmapLevels,
		Executor executor,
		CallbackInfoReturnable<SpriteLoader.Preparations> callback
	) {
		if (TextureAtlas.LOCATION_BLOCKS.equals(location)) {
			atlasStream$stitchStartNanos = System.nanoTime();
			AtlasStream.LOGGER.info(
				"Block atlas loaded {} sprites in {} ms; stitching started",
				sprites.size(),
				(atlasStream$stitchStartNanos - atlasStream$loadStartNanos) / 1_000_000L
			);
		}
		if (sprites.isEmpty() || atlasStream$fits(sprites, maxMipmapLevels, 1, maxSupportedTextureSize)) {
			return;
		}
		int limit = VirtualAtlasPolicy.available(location)
			? Math.max(maxSupportedTextureSize, VirtualAtlasPolicy.MAX_VIRTUAL_SIZE)
			: maxSupportedTextureSize;
		int divisor = 1;
		while (divisor < MAX_DIVISOR && !atlasStream$fits(sprites, maxMipmapLevels, divisor, limit)) {
			divisor <<= 1;
		}
		if (limit != maxSupportedTextureSize) {
			AtlasStream.LOGGER.info(
				"Atlas {} does not fit in {}x{}; stitching it as a virtual {}x{} layout",
				location,
				maxSupportedTextureSize,
				maxSupportedTextureSize,
				limit,
				limit
			);
			maxSupportedTextureSize = limit;
		}
		if (divisor == 1) {
			return;
		}
		for (SpriteContents sprite : sprites) {
			DownscalableSprite scalable = (DownscalableSprite) sprite;
			scalable.atlasStream$downscale(scalable.atlasStream$effectiveDivisor(divisor));
		}
		AtlasStream.LOGGER.warn(
			"Atlas {} still does not fit in {}x{}; downscaled its large sprites by {}x so it can be stitched",
			location,
			limit,
			limit,
			divisor
		);
	}

	/**
	 * Vanilla generates every sprite's mip chain on one thread, which dominates loading with large packs. Sprites
	 * are independent, so the same work is spread over the common pool; the results are identical.
	 */
	@WrapOperation(
		method = "stitch",
		at = @At(value = "INVOKE", target = "Ljava/util/concurrent/CompletableFuture;runAsync(Ljava/lang/Runnable;Ljava/util/concurrent/Executor;)Ljava/util/concurrent/CompletableFuture;")
	)
	private CompletableFuture<Void> atlasStream$parallelMipGeneration(
		Runnable vanilla,
		Executor executor,
		Operation<CompletableFuture<Void>> original,
		List<SpriteContents> sprites,
		@Local(name = "mipLevel") int mipLevel
	) {
		if (sprites.size() < 2) {
			return original.call(vanilla, executor);
		}
		return CompletableFuture.runAsync(() -> sprites.parallelStream().forEach(sprite -> sprite.increaseMipLevel(mipLevel)), executor);
	}

	@Inject(method = "stitch", at = @At("RETURN"))
	private void atlasStream$finishStitchTiming(
		List<SpriteContents> sprites,
		int maxMipmapLevels,
		Executor executor,
		CallbackInfoReturnable<SpriteLoader.Preparations> callback
	) {
		if (!TextureAtlas.LOCATION_BLOCKS.equals(location)) {
			return;
		}
		SpriteLoader.Preparations preparations = callback.getReturnValue();
		long stitchEndNanos = System.nanoTime();
		AtlasStream.LOGGER.info(
			"Block atlas stitched {} sprites into {}x{} in {} ms; mip generation scheduled",
			sprites.size(), preparations.width(), preparations.height(),
			(stitchEndNanos - atlasStream$stitchStartNanos) / 1_000_000L
		);
		preparations.readyForUpload().whenComplete((unused, failure) -> {
			long elapsedMillis = (System.nanoTime() - stitchEndNanos) / 1_000_000L;
			if (failure == null) {
				AtlasStream.LOGGER.info("Block atlas mip generation ready {} ms after stitching", elapsedMillis);
			} else {
				AtlasStream.LOGGER.error("Block atlas mip generation failed {} ms after stitching", elapsedMillis, failure);
			}
		});
	}

	@Unique
	private static boolean atlasStream$fits(List<SpriteContents> sprites, int maxMipmapLevels, int divisor, int limit) {
		int lowestOneBit = 1 << maxMipmapLevels;
		int minTexel = Integer.MAX_VALUE;
		SpriteFootprint[] footprints = new SpriteFootprint[sprites.size()];
		for (int i = 0; i < footprints.length; i++) {
			SpriteContents sprite = sprites.get(i);
			int d = ((DownscalableSprite) sprite).atlasStream$effectiveDivisor(divisor);
			int width = sprite.width() / d;
			int height = sprite.height() / d;
			footprints[i] = new SpriteFootprint(sprite.name(), width, height);
			minTexel = Math.min(minTexel, Math.min(width, height));
			lowestOneBit = Math.min(lowestOneBit, Math.min(Integer.lowestOneBit(width), Integer.lowestOneBit(height)));
		}
		int mipLevel = Math.min(Mth.log2(Math.min(minTexel, lowestOneBit)), maxMipmapLevels);
		Options options = Minecraft.getInstance().options;
		int anisotropyBit = options.textureFiltering().get() != TextureFilteringMethod.ANISOTROPIC ? 0 : options.maxAnisotropyBit().get();
		Stitcher<SpriteFootprint> stitcher = new Stitcher<>(limit, limit, mipLevel, anisotropyBit);
		for (SpriteFootprint footprint : footprints) {
			stitcher.registerSprite(footprint);
		}
		try {
			stitcher.stitch();
			return true;
		} catch (StitcherException exception) {
			return false;
		}
	}
}
