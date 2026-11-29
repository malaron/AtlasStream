package com.malaron.atlasstream.client.atlas;

import com.mojang.renderpearl.api.GpuFormat;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.backend.opengl.GlTexture;

// Wraps a near-atlas GL texture, including its non-sparse remap, for Sodium and Iris.
// It is never an FBO attachment, so no frame buffer cache is needed.
public final class SparseGlTexture extends GlTexture {
	private final boolean sparse;

	SparseGlTexture(String label, int width, int height, int mipLevels, int glId, boolean sparse) {
		super(
			GpuTexture.USAGE_COPY_DST | GpuTexture.USAGE_TEXTURE_BINDING,
			label,
			GpuFormat.RGBA8_UNORM,
			width,
			height,
			1,
			mipLevels,
			glId,
			null
		);
		this.sparse = sparse;
	}

	public boolean isSparse() {
		return sparse;
	}
}
