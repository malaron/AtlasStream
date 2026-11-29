package com.malaron.atlasstream.client.diagnostics;

import java.lang.reflect.Field;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.IdentityHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

import com.malaron.atlasstream.client.atlas.IrisPbrAtlasReducer;
import com.malaron.atlasstream.client.atlas.SparseGlTexture;
import com.malaron.atlasstream.client.mixin.AbstractTextureAccessor;

import com.mojang.renderpearl.api.textures.GpuTexture;

import net.minecraft.client.Minecraft;
import net.minecraft.client.renderer.texture.AbstractTexture;

// Estimates non-sparse registered textures at 4 bytes per pixel; this is not total GPU memory.
public final class VramReport {
	record Entry(String name, int width, int height, int layers, int mips, long bytes) {
	}

	private VramReport() {
	}

	private static List<String> cachedSummary = List.of();
	private static long cachedSummaryNanos;

	// Textures change rarely, so the F3 line refreshes at most once per second.
	public static synchronized List<String> summary() {
		long now = System.nanoTime();
		if (now - cachedSummaryNanos > 1_000_000_000L) {
			cachedSummaryNanos = now;
			cachedSummary = build(3);
		}
		return cachedSummary;
	}

	public static List<String> build(int topCount) {
		Set<GpuTexture> seen = java.util.Collections.newSetFromMap(new IdentityHashMap<>());
		List<Entry> entries = new ArrayList<>();
		Map<?, ?> registered = registeredTextures();
		if (registered != null) {
			for (Map.Entry<?, ?> mapEntry : registered.entrySet()) {
				if (mapEntry.getValue() instanceof AbstractTexture texture) {
					add(entries, seen, String.valueOf(mapEntry.getKey()), texture);
				}
			}
		}
		Class<?> holderInterface = null;
		try {
			holderInterface = Class.forName("net.irisshaders.iris.pbr.texture.PBRTextureHolder", false, VramReport.class.getClassLoader());
		} catch (ClassNotFoundException ignored) {
		}
		for (Map.Entry<Integer, Object> holder : IrisPbrAtlasReducer.loadedHolders().entrySet()) {
			Object value = holder.getValue();
			if (holderInterface == null) {
				break;
			}
			for (String method : new String[] {"normalTexture", "specularTexture"}) {
				try {
					Object texture = holderInterface.getMethod(method).invoke(value);
					if (texture instanceof AbstractTexture abstractTexture) {
						add(entries, seen, "iris-pbr:" + holder.getKey() + ":" + method, abstractTexture);
					}
				} catch (ReflectiveOperationException | RuntimeException ignored) {
				}
			}
		}
		long total = entries.stream().mapToLong(Entry::bytes).sum();
		entries.sort(Comparator.comparingLong(Entry::bytes).reversed());
		List<String> lines = new ArrayList<>();
		lines.add(String.format(
			"Registered non-sparse textures: %d, estimated %.2f GiB (4 bytes/texel; excludes sparse textures and other GPU allocations)",
			entries.size(), gib(total)
		));
		for (int index = 0; index < Math.min(topCount, entries.size()); index++) {
			Entry entry = entries.get(index);
			lines.add(String.format(
				"%.2f GiB  %dx%d x%d, %d mips  %s",
				gib(entry.bytes()), entry.width(), entry.height(), entry.layers(), entry.mips(), entry.name()
			));
		}
		return lines;
	}

	private static void add(List<Entry> entries, Set<GpuTexture> seen, String name, AbstractTexture texture) {
		GpuTexture gpu;
		try {
			gpu = ((AbstractTextureAccessor) texture).atlasStream$getTexture();
		} catch (RuntimeException exception) {
			return;
		}
		if (gpu == null || !seen.add(gpu) || (gpu instanceof SparseGlTexture sparse && sparse.isSparse())) {
			return;
		}
		long bytes = 0;
		int mips = Math.max(1, gpu.getMipLevels());
		int layers = Math.max(1, gpu.getDepthOrLayers());
		for (int mip = 0; mip < mips; mip++) {
			bytes += (long) Math.max(1, gpu.getWidth(mip)) * Math.max(1, gpu.getHeight(mip)) * layers * 4L;
		}
		entries.add(new Entry(name, gpu.getWidth(0), gpu.getHeight(0), layers, mips, bytes));
	}

	private static Map<?, ?> registeredTextures() {
		Object manager = Minecraft.getInstance().getTextureManager();
		for (Field field : manager.getClass().getDeclaredFields()) {
			if (Map.class.isAssignableFrom(field.getType())) {
				try {
					field.setAccessible(true);
					Map<?, ?> map = (Map<?, ?>) field.get(manager);
					if (map != null && map.values().stream().anyMatch(AbstractTexture.class::isInstance)) {
						return map;
					}
				} catch (ReflectiveOperationException | RuntimeException ignored) {
				}
			}
		}
		return null;
	}

	private static double gib(long bytes) {
		return bytes / (1024.0 * 1024.0 * 1024.0);
	}
}
