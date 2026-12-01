package com.malaron.atlasstream.client.atlas;

import java.io.IOException;
import java.io.InputStream;
import java.nio.ByteBuffer;
import java.nio.IntBuffer;
import java.util.ArrayList;
import java.util.Arrays;
import java.util.Iterator;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import java.util.concurrent.ConcurrentHashMap;
import java.util.concurrent.ConcurrentLinkedQueue;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.atomic.AtomicLong;

import com.malaron.atlasstream.AtlasStream;
import com.malaron.atlasstream.atlas.TranslucentMipAlpha;
import com.malaron.atlasstream.client.AtlasStreamClient;
import com.malaron.atlasstream.client.atlas.AtlasRuntimeState.PixelAverager;
import com.malaron.atlasstream.client.diagnostics.LodPerformanceStats;
import com.malaron.atlasstream.client.mixin.AbstractTextureAccessor;
import com.malaron.atlasstream.client.mixin.SpriteContentsAccessor;
import com.malaron.atlasstream.client.sodium.SodiumChunkMeshPriority;
import com.malaron.atlasstream.lod.LodConfig;
import com.malaron.atlasstream.lod.SectionLodPolicy;
import com.malaron.atlasstream.streaming.NearMovementLookahead;
import com.malaron.atlasstream.streaming.NearestSpriteDemand;
import com.malaron.atlasstream.streaming.SparsePageRuns;
import com.malaron.atlasstream.streaming.StreamingWorkBudget;
import com.malaron.atlasstream.streaming.compact.CompactAtlasPriority;
import com.malaron.atlasstream.streaming.compact.CompactFreeSlots;
import com.malaron.atlasstream.streaming.compact.CompactHybridLayout;
import com.malaron.atlasstream.streaming.compact.CompactPendingQueue;
import com.malaron.atlasstream.streaming.compact.CompactSectionResidency;
import com.malaron.atlasstream.streaming.compact.CompactSlotFallback;
import com.malaron.atlasstream.streaming.compact.RecentVisibleSprites;

import com.mojang.blaze3d.platform.NativeImage;
import com.mojang.blaze3d.systems.RenderSystem;
import com.mojang.renderpearl.api.textures.GpuTexture;
import com.mojang.renderpearl.api.textures.GpuTextureView;

import net.minecraft.client.renderer.texture.AbstractTexture;
import net.minecraft.client.renderer.texture.MipmapStrategy;
import net.minecraft.client.renderer.texture.TextureAtlasSprite;
import net.minecraft.resources.Identifier;
import net.minecraft.server.packs.resources.Resource;
import net.minecraft.server.packs.resources.ResourceManager;

import org.lwjgl.opengl.ARBSparseTexture;
import org.lwjgl.opengl.GL11;
import org.lwjgl.opengl.GL12;
import org.lwjgl.opengl.GL15;
import org.lwjgl.opengl.GL21;
import org.lwjgl.opengl.GL30;
import org.lwjgl.opengl.GL42;
import org.lwjgl.opengl.GL;
import org.lwjgl.system.MemoryUtil;

// Full-resolution albedo/normal/specular atlases backed by OpenGL sparse textures. They keep the original atlas
// layout, so terrain UVs are unchanged, but physical memory is committed only for sprites terrain actually uses.
public final class NearAtlas implements AutoCloseable {
	private static final int PAGE = 128;
	private static final AtomicLong RESIDENCY_REVISION = new AtomicLong();
	// -Datlasstream.compactSize=<texels> shrinks the compact atlas to force overflow when testing.
	private static final int MAX_COMPACT_SIZE = Integer.getInteger("atlasstream.compactSize", 16384);
	private static final boolean HYBRID_REQUESTED = Boolean.getBoolean("atlasstream.hybridCompact");
	private static final boolean PRESERVE_TRANSPARENT_MIPS =
		Boolean.parseBoolean(System.getProperty("atlasstream.preserveTransparentMips", "true"));
	private static final int DEFAULT_NORMAL = 0xFF8080FF;
	private static final int DEFAULT_SPECULAR = 0;
	private static final int MAX_NEW_JOBS_PER_TICK = 8;
	private static final int MAX_UPLOADS_PER_TICK = 8;
	private static final long COMPACT_PREPARE_BUDGET_NANOS = 4_000_000L;
	private static final long COMPACT_UPLOAD_BUDGET_NANOS = 4_000_000L;
	private static final int MAX_ANIMATIONS_IN_FLIGHT = 48;
	private static final int MAX_ANIMATION_UPLOADS_PER_TICK = 24;
	private static final FrameKey FIRST_FRAME = new FrameKey(0, 0, 0.0F);

	// Dimensions of the physical textures. In compact mode they are smaller than the vanilla layout (bigWidth x
	// bigHeight) and sprites live in slots found through the remap texture.
	private final int width;
	private final int height;
	private final int bigWidth;
	private final int bigHeight;
	private final boolean compact;
	private final int cell;
	private final int cellsX;
	private final int cellsY;
	private int remapId;
	private GpuTexture remapTexture;
	private GpuTextureView remapView;
	private final List<int[]> shelves = new ArrayList<>();
	private CompactFreeSlots freeSlots = new CompactFreeSlots();
	private CompactHybridLayout hybridLayout;
	private int shelfCursorY;
	private boolean misalignedLogged;
	private boolean overflowLogged;
	private int overflowCount;
	// Set when the compact atlas had no free slot; makes the next refresh evict sprites nobody needs.
	private boolean slotsFull;
	// Sprites that found no free slot. They stay in `requested` so nothing re-queues them until a slot is freed.
	private final java.util.LinkedHashSet<TextureAtlasSprite> waitingForSlot = new java.util.LinkedHashSet<>();
	private int freedSlots;
	private long lastPressureLog;
	// Nearest distance in blocks from the camera to a section using each sprite; render thread only.
	private java.util.Map<TextureAtlasSprite, Double> spriteDistance = new java.util.HashMap<>();
	private Set<TextureAtlasSprite> preferredSprites = Set.of();
	private Set<TextureAtlasSprite> visibleSprites = Set.of();
	private final RecentVisibleSprites<TextureAtlasSprite> recentVisible = new RecentVisibleSprites<>();
	private static final boolean VISIBILITY_PRIORITY = Boolean.parseBoolean(
		System.getProperty("atlasstream.nearVisibilityPriority", "true"));
	private static final long VISIBLE_GRACE_NANOS = 1_000_000_000L;
	private static final int MAX_VISIBILITY_SWAPS_PER_REFRESH = 2;
	private int visibilitySwapsThisRefresh;
	private long visibilitySwaps;
	private final NearMovementLookahead movementLookahead = new NearMovementLookahead();
	private static final long PRESSURE_EVICT_BUDGET_NANOS = 6_000_000L;
	private static final int LARGE_SLOT_MIN_SIDE = 512;
	// One 1088-row shelf holds 15 large slots at 16384 wide; the atlas is sparse, so unused rows cost no VRAM.
	private static final int LARGE_SHELF_RESERVE_ROWS = 1088;
	private static final int MAX_PRESSURE_EVICTIONS_PER_REFRESH = 128;
	private static final double PRESSURE_SWAP_MARGIN_BLOCKS = 8.0;
	// A touched sprite not drawn for this long (while a touched one is waiting) may give up its slot.
	private static final long PREFERRED_STALE_NANOS = 500_000_000L;
	private final int mipLevels;
	private final ResourceManager resourceManager;
	private final Layer albedo;
	private final Layer normal;
	private final Layer specular;
	private GpuTextureView albedoBaseMipView;
	private boolean albedoBaseMipOnly;
	private final AbstractTexture normalWrapper = new Wrapper();
	private final AbstractTexture specularWrapper = new Wrapper();
	private final ExecutorService executor = Executors.newFixedThreadPool(
		Math.max(3, Math.min(8, Runtime.getRuntime().availableProcessors() / 2)),
		runnable -> {
			Thread thread = new Thread(runnable, "AtlasStream near-atlas loader");
			thread.setDaemon(true);
			return thread;
		}
	);
	private final Set<TextureAtlasSprite> requested = ConcurrentHashMap.newKeySet();
	private final java.util.Map<Long, Set<TextureAtlasSprite>> sectionSprites = new ConcurrentHashMap<>();
	private final java.util.Map<TextureAtlasSprite, Long> lastTouched = new ConcurrentHashMap<>();
	private final java.util.Map<TextureAtlasSprite, Long> lastNeeded = new java.util.HashMap<>();
	private final java.util.Map<TextureAtlasSprite, long[]> pagesBySprite = new java.util.HashMap<>();
	private final java.util.Map<Long, Integer> pageRefs = new java.util.HashMap<>();
	// Experimental: far near-atlas sprites live in slots holding a 2^shift downscaled copy (with its own mip chain),
	// so they take 1/4 or 1/16 of the slot area. The remap texture carries the shift to the shaders.
	// On by default; nearMipTiering is the older name of the same switch.
	private static final boolean SLOT_SCALING = Boolean.parseBoolean(System.getProperty(
		"atlasstream.nearSlotScaling", System.getProperty("atlasstream.nearMipTiering", "true")));
	private static final double[] SHIFT_BLOCKS = {
		Double.parseDouble(System.getProperty("atlasstream.nearMip0Blocks", "8")),
		Double.parseDouble(System.getProperty("atlasstream.nearMip1Blocks", "14")),
		Double.parseDouble(System.getProperty("atlasstream.nearMip2Blocks", "28"))
	};
	private static final double SHIFT_HYSTERESIS_BLOCKS = 6.0;
	private static final int MAX_SHIFT_LIMIT = Integer.getInteger("atlasstream.nearMaxShift", 3);
	private static final boolean SHRINK_MOVES = !"false".equals(System.getProperty("atlasstream.nearShrinkMove"));
	private static final int MAX_RESCALES_IN_FLIGHT = 6;
	private static final int MIN_SHIFTED_SIDE = 64;
	private static final double BUDGET_GPU_FRACTION = Double.parseDouble(System.getProperty("atlasstream.vramBudgetFraction", "0.25"));
	private static final double MIN_PRESSURE_SCALE = 0.3;
	private static final long PRESSURE_ADJUST_NANOS = 500_000_000L;
	// Dedicated GPU memory in bytes where the driver reports it (NVIDIA), else -1.
	private static final long GPU_MEMORY_BYTES = detectGpuMemoryBytes();
	private double pressureScale = 1.0;
	private long lastPressureAdjust;
	private final java.util.Set<TextureAtlasSprite> rescaling = new java.util.HashSet<>();
	private int rescaledUp;
	private int rescaledDown;
	private int animatedFallbacks;
	private int staleAnimationFrames;
	private long growEvictionAttempts;
	private long growScansAvoided;
	private long growEvictions;
	private long growsAfterEviction;
	private String lastGrowEviction = "none";
	private String lastGrowAfterEviction = "none";
	private final java.util.Map<TextureAtlasSprite, String> growthVictims = new java.util.HashMap<>();
	private volatile Set<TextureAtlasSprite> activeSprites = Set.of();
	private volatile double nearReach = -1.0;
	private volatile double cameraX;
	private volatile double cameraY;
	private volatile double cameraZ;
	private int activeRefreshTicks;
	private int evictedSprites;
	private static final double SECTION_RADIUS = 14.0;
	// Sprites of sections this far beyond the draw distance are kept resident, so they are ready when a section turns near.
	private static final double PREFETCH_BLOCKS = 32.0;
	private static final long TOUCH_RECENT_NANOS = 2_000_000_000L;
	private static final long TOUCH_FORGET_NANOS = 60_000_000_000L;
	private static final long EVICT_GRACE_NANOS = 10_000_000_000L;
	private static final int MAX_EVICTIONS_PER_REFRESH = 4;
	// Decommitting sparse pages is slow in the driver, so release memory gradually rather than in one frame.
	private static final long EVICT_BUDGET_NANOS = 400_000L;
	private final ConcurrentLinkedQueue<TextureAtlasSprite> incoming = new ConcurrentLinkedQueue<>();
	private final com.malaron.atlasstream.streaming.compact.CompactPendingQueue<TextureAtlasSprite> compactPending =
		new com.malaron.atlasstream.streaming.compact.CompactPendingQueue<>();
	private final java.util.ArrayDeque<TextureAtlasSprite> retryIncoming = new java.util.ArrayDeque<>();
	private final List<Job> jobs = new ArrayList<>();
	private final java.util.Map<TextureAtlasSprite, Geometry> resident = new java.util.HashMap<>();
	private final java.util.Map<TextureAtlasSprite, FrameKey> lastFrame = new java.util.HashMap<>();
	private final java.util.LinkedHashMap<TextureAtlasSprite, FrameKey> pendingFrames = new java.util.LinkedHashMap<>();
	private final java.util.LinkedHashMap<TextureAtlasSprite, PreparedFrame> preparing = new java.util.LinkedHashMap<>();
	private int residentSprites;
	private double averageBacklog;
	private int peakBacklog;
	private int displayedPeak;
	private int uploadedThisWindow;
	private int uploadsPerSecond;
	private int windowTicks;
	private int failedSprites;
	private static final long WARM_MIN_NANOS = 1_500_000_000L;
	private static final long WARM_MAX_NANOS = 15_000_000_000L;
	private final long createdNanos = System.nanoTime();
	private volatile boolean warm;
	private volatile boolean closed;
	private volatile boolean failed;

	private NearAtlas(
		int bigWidth,
		int bigHeight,
		int width,
		int height,
		int mipLevels,
		ResourceManager resourceManager,
		boolean compact
	) {
		this.width = width;
		this.height = height;
		this.bigWidth = bigWidth;
		this.bigHeight = bigHeight;
		this.compact = compact;
		this.cell = 1 << (mipLevels - 1);
		this.cellsX = bigWidth / cell;
		this.cellsY = bigHeight / cell;
		// The first cell row is reserved as the target for sprites that are not resident.
		this.shelfCursorY = cell;
		this.mipLevels = mipLevels;
		this.resourceManager = resourceManager;
		Layer createdAlbedo = null;
		Layer createdNormal = null;
		Layer createdSpecular = null;
		try {
			createdAlbedo = Layer.create("AtlasStream near albedo atlas", width, height, mipLevels);
			createdNormal = Layer.create("AtlasStream near normal atlas", width, height, mipLevels);
			createdSpecular = Layer.create("AtlasStream near specular atlas", width, height, mipLevels);
			if (compact) {
				createRemapTexture();
			}
		} catch (RuntimeException | Error exception) {
			closeQuietly(createdAlbedo);
			closeQuietly(createdNormal);
			closeQuietly(createdSpecular);
			closeRemap();
			executor.shutdownNow();
			throw exception;
		}
		this.albedo = createdAlbedo;
		this.normal = createdNormal;
		this.specular = createdSpecular;
		((AbstractTextureAccessor) normalWrapper).atlasStream$setTexture(normal.texture);
		((AbstractTextureAccessor) normalWrapper).atlasStream$setTextureView(normal.view);
		((AbstractTextureAccessor) specularWrapper).atlasStream$setTexture(specular.texture);
		((AbstractTextureAccessor) specularWrapper).atlasStream$setTextureView(specular.view);
		IrisPbrAtlasReducer.registerHolder(albedo.id, normalWrapper, specularWrapper);
	}

	static NearAtlas create(int width, int height, int mipLevels, ResourceManager resourceManager) {
		try {
			boolean sparse = GL.getCapabilities().GL_ARB_sparse_texture;
			if (!sparse) {
				AtlasStream.LOGGER.info(
					"Sparse textures are unavailable (device {}, GL_ARB_sparse_texture={}); Iris terrain stays on the reduced atlas",
					RenderSystem.getDevice().getClass().getName(), sparse
				);
				return null;
			}
			int maximum = GL11.glGetInteger(ARBSparseTexture.GL_MAX_SPARSE_TEXTURE_SIZE_ARB);
			if (width > maximum || height > maximum
					|| width % PAGE != 0 || height % PAGE != 0
					|| (width >> (mipLevels - 1)) < PAGE || (height >> (mipLevels - 1)) < PAGE) {
				return createCompact(width, height, mipLevels, maximum, resourceManager);
			}
			NearAtlas atlas = new NearAtlas(width, height, width, height, mipLevels, resourceManager, false);
			RESIDENCY_REVISION.incrementAndGet();
			AtlasStream.LOGGER.info(
				"Created sparse near atlases {}x{} with {} mips (page {}x{}); memory is committed per used sprite",
				width, height, mipLevels, PAGE, PAGE
			);
			return atlas;
		} catch (RuntimeException | Error exception) {
			AtlasStream.LOGGER.error("Could not create sparse near atlases; Iris terrain stays on the reduced atlas", exception);
			return null;
		}
	}

	// For layouts too large for a sparse texture: a smaller sparse atlas holds the sprites near the camera, and a
	// remap texture sends each terrain vertex's layout UV to the sprite's slot there.
	private static NearAtlas createCompact(
		int bigWidth,
		int bigHeight,
		int mipLevels,
		int sparseMaximum,
		ResourceManager resourceManager
	) {
		int cell = 1 << (mipLevels - 1);
		int size = Math.min(sparseMaximum, MAX_COMPACT_SIZE);
		size -= size % PAGE;
		int maxTexture = GL11.glGetInteger(GL11.GL_MAX_TEXTURE_SIZE);
		if (bigWidth % cell != 0 || bigHeight % cell != 0 || (size >> (mipLevels - 1)) < PAGE
				|| bigWidth / cell > maxTexture || bigHeight / cell + 1 > maxTexture || bigWidth / cell < 2) {
			AtlasStream.LOGGER.info(
				"Atlas {}x{} with {} mips does not suit sparse textures; Iris terrain stays on the reduced atlas",
				bigWidth, bigHeight, mipLevels
			);
			return null;
		}
		NearAtlas atlas = new NearAtlas(bigWidth, bigHeight, size, size, mipLevels, resourceManager, true);
		RESIDENCY_REVISION.incrementAndGet();
		AtlasStream.LOGGER.info(
			"Created compact sparse near atlases {}x{} with {} mips for a {}x{} layout; terrain UVs are remapped in the vertex shader",
			size, size, mipLevels, bigWidth, bigHeight
		);
		return atlas;
	}

	boolean isUsable() {
		return !closed && !failed;
	}

	List<TextureAtlasSprite> residentSpriteList() {
		return new java.util.ArrayList<>(resident.keySet());
	}

	boolean isResident(TextureAtlasSprite sprite) {
		return isUsable() && resident.containsKey(sprite);
	}

	float[] remapUv(TextureAtlasSprite sprite, float u, float v) {
		Geometry geometry = resident.get(sprite);
		if (geometry == null) {
			return new float[] {u, v};
		}
		float sourceX = u * bigWidth;
		float sourceY = v * bigHeight;
		float scale = 1.0F / (1 << geometry.shift);
		float mappedX = geometry.x + (sourceX - geometry.bigX) * scale;
		float mappedY = geometry.y + (sourceY - geometry.bigY) * scale;
		return new float[] {mappedX / width, mappedY / height};
	}

	public static long residencyRevision() {
		return RESIDENCY_REVISION.get();
	}

	boolean isCompact() {
		return compact;
	}

	public static boolean hybridRequested() {
		return HYBRID_REQUESTED;
	}

	boolean isHybrid() {
		return hybridLayout != null;
	}

	void initializeHybrid(
		int factor, List<NativeImage> lowAlbedo, IrisPbrAtlasReducer.Images lowPbr
	) {
		if (!compact || !HYBRID_REQUESTED) {
			return;
		}
		CompactHybridLayout layout = CompactHybridLayout.create(width, height, bigWidth, bigHeight, factor, mipLevels, PAGE);
		if (lowPbr == null || lowAlbedo.size() != mipLevels
				|| lowPbr.normal().size() != mipLevels || lowPbr.specular().size() != mipLevels) {
			throw new IllegalStateException("Hybrid compact atlas requires complete albedo and PBR mip chains");
		}
		for (List<NativeImage> images : List.of(lowAlbedo, lowPbr.normal(), lowPbr.specular())) {
			for (int level = 0; level < mipLevels; level++) {
				NativeImage image = images.get(level);
				if (image.getWidth() != Math.max(1, layout.fallbackWidth() >> level)
						|| image.getHeight() != Math.max(1, layout.fallbackHeight() >> level)) {
					throw new IllegalStateException("Hybrid compact atlas fallback dimensions do not match");
				}
			}
		}
		initializeHybridLayer(albedo, lowAlbedo);
		initializeHybridLayer(normal, lowPbr.normal());
		initializeHybridLayer(specular, lowPbr.specular());
		int previousBinding = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		try {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, remapId);
			uploadRemapRect(1, cellsY, 1, 1, new int[] {packBytes(cell, factor, 0, 0)});
			checkGl("enabling hybrid compact atlas remapping");
		} finally {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousBinding);
		}
		freeSlots = layout.createStreamedSlots();
		hybridLayout = layout;
		AtlasStream.LOGGER.info(
			"Experimental hybrid compact atlas enabled: fallback {}x{}, reserved {}x{}, committed {} MiB",
			layout.fallbackWidth(), layout.fallbackHeight(), layout.reservedWidth(), layout.reservedHeight(),
			committedBytes() / (1024 * 1024)
		);
	}

	private void initializeHybridLayer(Layer layer, List<NativeImage> images) {
		int previousBinding = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		try {
			clearGlErrors();
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, layer.id);
			for (int level = 0; level < images.size(); level++) {
				NativeImage image = images.get(level);
				int pagesX = Math.ceilDiv(image.getWidth(), PAGE);
				int pagesY = Math.ceilDiv(image.getHeight(), PAGE);
				int commitWidth = Math.min(pagesX * PAGE, width >> level);
				int commitHeight = Math.min(pagesY * PAGE, height >> level);
				ARBSparseTexture.glTexPageCommitmentARB(
					GL11.GL_TEXTURE_2D, level, 0, 0, 0, commitWidth, commitHeight, 1, true
				);
				checkGl("committing hybrid compact fallback pages");
				for (int y = 0; y < pagesY; y++) {
					for (int x = 0; x < pagesX; x++) {
						layer.committedPages.add(((long) level << 48) | ((long) x << 24) | y);
					}
				}
				layer.committedBytes += (long) commitWidth * commitHeight * 4;
			}
			var encoder = RenderSystem.getDevice().createCommandEncoder();
			for (int level = 0; level < images.size(); level++) {
				encoder.writeToTexture(layer.texture, images.get(level), level, 0, 0, 0);
			}
			encoder.submit();
			checkGl("uploading hybrid compact fallback");
		} finally {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousBinding);
		}
	}

	void updateHybridAnimation(int x, int y, List<NativeImage> images) {
		if (!isHybrid() || !isUsable()) {
			return;
		}
		try {
			if (images.size() != mipLevels) {
				throw new IllegalStateException("Hybrid compact animation has an incomplete mip chain");
			}
			var encoder = RenderSystem.getDevice().createCommandEncoder();
			for (int level = 0; level < images.size(); level++) {
				NativeImage image = images.get(level);
				int left = x >> level;
				int top = y >> level;
				if (left < 0 || top < 0
						|| left + image.getWidth() > Math.max(1, hybridLayout.fallbackWidth() >> level)
						|| top + image.getHeight() > Math.max(1, hybridLayout.fallbackHeight() >> level)) {
					throw new IllegalStateException("Hybrid compact animation exceeds fallback bounds");
				}
				encoder.writeToTexture(albedo.texture, image, level, 0, left, top);
			}
			encoder.submit();
		} catch (RuntimeException exception) {
			failed = true;
			RESIDENCY_REVISION.incrementAndGet();
			AtlasStream.LOGGER.error("Could not update hybrid compact animation; near atlas disabled", exception);
		}
	}

	GpuTextureView remapView() {
		return remapView;
	}

	int remapGlId() {
		return remapId;
	}

	private void createRemapTexture() {
		int rows = cellsY + 1;
		int previousBinding = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		clearGlErrors();
		int id = GL11.glGenTextures();
		try {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MIN_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL11.GL_TEXTURE_MAG_FILTER, GL11.GL_NEAREST);
			GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, 0);
			GL42.glTexStorage2D(GL11.GL_TEXTURE_2D, 1, GL11.GL_RGBA8, cellsX, rows);
			int previousAlignment = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
			int previousRowLength = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
			GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
			GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
			ByteBuffer zeros = MemoryUtil.memCalloc(cellsX * rows * 4);
			try {
				GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, 0, 0, cellsX, rows, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, zeros);
			} finally {
				MemoryUtil.memFree(zeros);
				GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, previousAlignment);
				GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, previousRowLength);
			}
			// Header texels: physical atlas size minus one (16 bits per axis), then the cell size.
			uploadRemapRect(0, cellsY, 2, 1, new int[] {
				packBytes((width - 1) & 0xFF, (width - 1) >> 8, (height - 1) & 0xFF, (height - 1) >> 8),
				packBytes(cell, 0, 0, 0)
			});
			checkGl("allocating the near remap texture");
		} catch (RuntimeException | Error exception) {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousBinding);
			GL11.glDeleteTextures(id);
			throw exception;
		}
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousBinding);
		GpuTexture texture = new SparseGlTexture("AtlasStream near remap", cellsX, rows, 1, id, false);
		try {
			remapView = RenderSystem.getDevice().createTextureView(texture);
		} catch (RuntimeException | Error exception) {
			texture.close();
			throw exception;
		}
		remapId = id;
		remapTexture = texture;
	}

	private static int packBytes(int r, int g, int b, int a) {
		return (a & 0xFF) << 24 | (b & 0xFF) << 16 | (g & 0xFF) << 8 | (r & 0xFF);
	}

	// Uploads a rectangle of remap texels; the caller has the remap texture bound or passes through here.
	private void uploadRemapRect(int x, int y, int w, int h, int[] texels) {
		int previousBinding = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		int alignment = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
		int rowLength = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
		int skipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
		int skipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
		ByteBuffer buffer = MemoryUtil.memAlloc(texels.length * 4);
		try {
			if (remapId != 0) {
				GL11.glBindTexture(GL11.GL_TEXTURE_2D, remapId);
			}
			GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
			GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
			GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
			GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
			buffer.asIntBuffer().put(texels);
			GL11.glTexSubImage2D(GL11.GL_TEXTURE_2D, 0, x, y, w, h, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buffer);
		} finally {
			MemoryUtil.memFree(buffer);
			GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, alignment);
			GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, rowLength);
			GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, skipPixels);
			GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, skipRows);
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousBinding);
		}
	}

	// Points the layout cells of a sprite's slot at its compact slot (mapped) or clears them. Each entry holds the
	// destination cell origin in units of (cell >> shift) plus the shift; see IrisNearRemapMixin.
	private void writeRemap(Geometry g, boolean mapped) {
		int cx = g.bigX / cell;
		int cy = g.bigY / cell;
		int cw = Math.min(Math.ceilDiv(g.width + 2 * g.padX, cell), cellsX - cx);
		int ch = Math.min(Math.ceilDiv(g.height + 2 * g.padY, cell), cellsY - cy);
		if (cw <= 0 || ch <= 0) {
			return;
		}
		int[] texels = new int[cw * ch];
		if (mapped) {
			int unit = cell >> g.shift;
			for (int j = 0; j < ch; j++) {
				int uy = g.y / unit + j;
				for (int i = 0; i < cw; i++) {
					int ux = g.x / unit + i;
					int alpha = 0x80 | (((uy >> 12) & 1) << 6) | (g.shift << 4) | ((uy >> 8) & 0x0F);
					texels[j * cw + i] = packBytes(ux & 0xFF, ux >> 8, uy & 0xFF, alpha);
				}
			}
		}
		uploadRemapRect(cx, cy, cw, ch, texels);
	}

	// Finds a free slot of the given size, aligned to the cell size, in the compact atlas.
	private int[] allocateSlot(int w, int h) {
		int[] free = freeSlots.allocate(w, h);
		if (free != null) {
			return free;
		}
		if (isHybrid()) {
			return null;
		}
		for (int[] shelf : shelves) {
			if (shelf[1] == h && shelf[2] + w <= width) {
				int[] slot = {shelf[2], shelf[0]};
				shelf[2] += w;
				return slot;
			}
		}
		// Small shelves stop at the reserve line so oversized sprites (entity sheets) can still start a shelf later.
		boolean large = Math.min(w, h) >= LARGE_SLOT_MIN_SIDE;
		int limit = large ? height : height - LARGE_SHELF_RESERVE_ROWS;
		if (shelfCursorY + h > limit || w > width) {
			return null;
		}
		shelves.add(new int[] {shelfCursorY, h, w});
		int[] slot = {0, shelfCursorY};
		shelfCursorY += h;
		return slot;
	}

	private void freeSlot(Geometry g) {
		if (compact) {
			freeSlots.releaseSlot(g.x, g.y, g.slotW, g.slotH);
		}
	}

	private void closeRemap() {
		if (remapView != null) {
			remapView.close();
			remapView = null;
		}
		if (remapTexture != null) {
			remapTexture.close();
			remapTexture = null;
		}
	}

	GpuTexture albedoTexture() {
		return albedo.texture;
	}

	public int albedoGlId() {
		return albedo.id;
	}

	public void setAlbedoBaseMipOnly(boolean enabled) {
		if (enabled && albedoBaseMipView == null) {
			albedoBaseMipView = RenderSystem.getDevice().createTextureView(albedo.texture, 0, 1);
		}
		albedoBaseMipOnly = enabled;
	}

	GpuTextureView albedoView() {
		return albedo.view;
	}

	GpuTextureView terrainAlbedoView() {
		return albedoBaseMipOnly ? albedoBaseMipView : albedo.view;
	}

	// Safe to call from chunk-build threads.
	void request(TextureAtlasSprite sprite) {
		if (!closed && !failed && requested.add(sprite)) {
			incoming.add(sprite);
		}
	}

	// Safe to call from chunk-build threads. Records the sprites a section uses and, when the section is close
	// enough to be drawn from this atlas soon, requests them so they are resident before the section renders.
	void noteTerrainSprite(TextureAtlasSprite sprite, long sectionKey) {
		if (sectionKey == Long.MIN_VALUE) {
			request(sprite);
			return;
		}
		if (sectionSprites.computeIfAbsent(sectionKey, ignored -> ConcurrentHashMap.newKeySet()).add(sprite)) {
			RESIDENCY_REVISION.incrementAndGet();
		}
		double reach = nearReach;
		if (reach >= 0.0) {
			double dx = SodiumChunkMeshPriority.sectionX(sectionKey) * 16.0 + 8.0 - cameraX;
			double dy = SodiumChunkMeshPriority.sectionY(sectionKey) * 16.0 + 8.0 - cameraY;
			double dz = SodiumChunkMeshPriority.sectionZ(sectionKey) * 16.0 + 8.0 - cameraZ;
			if (Math.sqrt(dx * dx + dy * dy + dz * dz) - SECTION_RADIUS <= reach) {
				request(sprite);
			}
		}
	}

	// Render thread. In compact mode a sprite without a slot draws as a hole, so a section may only use this atlas
	// once every sprite it uses is resident; otherwise it is drawn from the reduced atlas.
	boolean sectionResolved(long sectionKey) {
		return CompactSectionResidency.resolved(
			compact, isHybrid(), sectionSprites.get(sectionKey), resident::containsKey
		);
	}

	// Called when a section is about to be re-meshed; its sprite list is rebuilt by the mesh task.
	void clearSection(long sectionKey) {
		sectionSprites.put(sectionKey, ConcurrentHashMap.newKeySet());
		RESIDENCY_REVISION.incrementAndGet();
	}

	// For sprites drawn without a section (held items, entities, particles): resident while they keep being drawn.
	void touch(TextureAtlasSprite sprite) {
		if (closed || failed) {
			return;
		}
		lastTouched.put(sprite, System.nanoTime());
		request(sprite);
	}

	// Render thread only. Works out which sprites are needed (and so resident), which of those animate, and frees
	// sprites nobody needs when the atlas is over budget.
	private void refreshSprites() {
		LodConfig config = AtlasStreamClient.getConfig();
		double radius = config.highResolutionDistance();
		long now = System.nanoTime();
		var minecraft = net.minecraft.client.Minecraft.getInstance();
		var cameraEntity = minecraft.gameRenderer.mainCamera();
		var camera = cameraEntity.position();
		cameraX = camera.x;
		cameraY = camera.y;
		cameraZ = camera.z;
		movementLookahead.update(camera.x, camera.z, now);

		Set<TextureAtlasSprite> active = new java.util.HashSet<>();
		Set<TextureAtlasSprite> preferred = new java.util.HashSet<>();
		Set<TextureAtlasSprite> visibleSpritesNow = new java.util.HashSet<>();
		var demand = new com.malaron.atlasstream.streaming.NearestSpriteDemand<TextureAtlasSprite>();
		Set<TextureAtlasSprite> needed = demand.sprites();
		if (radius > 0.0) {
			var forward = cameraEntity.forwardVector();
			double drawReach = radius + config.hysteresis();
			double reach = drawReach + PREFETCH_BLOCKS;
			nearReach = reach;
			double aspect = (double) minecraft.getWindow().getWidth() / Math.max(1, minecraft.getWindow().getHeight());
			// Cone around the view direction that covers the frustum corners, plus a small margin.
			double halfAngle = Math.atan(Math.tan(Math.toRadians(cameraEntity.getFov()) / 2.0) * Math.sqrt(1.0 + aspect * aspect))
				+ Math.toRadians(8.0);
			long aheadSection = SodiumChunkMeshPriority.packSection(
				(int) Math.floor(movementLookahead.targetX(camera.x) / 16.0), (int) Math.floor(camera.y / 16.0),
				(int) Math.floor(movementLookahead.targetZ(camera.z) / 16.0)
			);
			for (java.util.Map.Entry<Long, Set<TextureAtlasSprite>> entry : sectionSprites.entrySet()) {
				long key = entry.getKey();
				int sectionX = SodiumChunkMeshPriority.sectionX(key);
				int sectionY = SodiumChunkMeshPriority.sectionY(key);
				int sectionZ = SodiumChunkMeshPriority.sectionZ(key);
				double dx = sectionX * 16.0 + 8.0 - camera.x;
				double dy = sectionY * 16.0 + 8.0 - camera.y;
				double dz = sectionZ * 16.0 + 8.0 - camera.z;
				double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
				if (distance - SECTION_RADIUS > reach) {
					continue;
				}
				double nearest = compact
					? com.malaron.atlasstream.lod.SectionLodPolicy.distanceToSection(
						sectionX, sectionY, sectionZ, camera.x, camera.y, camera.z)
					: Math.max(0.0, distance - SECTION_RADIUS);
				for (TextureAtlasSprite sprite : entry.getValue()) {
					demand.record(sprite, nearest);
				}
				if (key == aheadSection || CompactAtlasPriority.isImmediateSection(
						sectionX, sectionY, sectionZ, camera.x, camera.y, camera.z)) {
					preferred.addAll(entry.getValue());
				}
				boolean visible = CompactAtlasPriority.sectionMayBeVisible(
					dx, dy, dz, forward.x(), forward.y(), forward.z(), drawReach, halfAngle, SECTION_RADIUS
				);
				if (visible) {
					for (TextureAtlasSprite sprite : entry.getValue()) {
						visibleSpritesNow.add(sprite);
						if (sprite.contents().isAnimated()) {
							active.add(sprite);
						}
					}
				}
			}
		} else {
			nearReach = -1.0;
		}

		java.util.Iterator<java.util.Map.Entry<TextureAtlasSprite, Long>> touched = lastTouched.entrySet().iterator();
		while (touched.hasNext()) {
			java.util.Map.Entry<TextureAtlasSprite, Long> entry = touched.next();
			long age = now - entry.getValue();
			if (age > TOUCH_FORGET_NANOS) {
				touched.remove();
			} else if (age <= TOUCH_RECENT_NANOS) {
				demand.record(entry.getKey(), 0.0);
				preferred.add(entry.getKey());
				visibleSpritesNow.add(entry.getKey());
				if (entry.getKey().contents().isAnimated()) {
					active.add(entry.getKey());
				}
			}
		}
		waitingForSlot.removeIf(sprite -> {
			if (needed.contains(sprite)) {
				return false;
			}
			requested.remove(sprite);
			return true;
		});
		for (TextureAtlasSprite sprite : needed) {
			request(sprite);
			if (resident.containsKey(sprite)) {
				lastNeeded.put(sprite, now);
			}
		}
		activeSprites = active;
		spriteDistance = demand.distances();
		preferredSprites = preferred;
		visibleSprites = VISIBILITY_PRIORITY
			? recentVisible.update(visibleSpritesNow, now, VISIBLE_GRACE_NANOS) : Set.of();
		visibilitySwapsThisRefresh = 0;
		compactPending.prioritiesChanged();
		retryIncoming.removeIf(sprite -> {
			if (needed.contains(sprite)) {
				return false;
			}
			requested.remove(sprite);
			return true;
		});
		List<TextureAtlasSprite> retries = new ArrayList<>(retryIncoming);
		retries.sort(this::comparePriority);
		retryIncoming.clear();
		retryIncoming.addAll(retries);
		if (!waitingForSlot.isEmpty() && radius > 0.0) {
			boolean recording = LodPerformanceStats.isRecording();
			long start = recording ? System.nanoTime() : 0;
			int beforeEvictions = evictedSprites;
			evictForWaitingSprites(needed, now);
			if (recording) {
				LodPerformanceStats.recordNearPressure(System.nanoTime() - start, evictedSprites - beforeEvictions);
			}
		}
		adjustPressure(config, now);
		evictUnneeded(needed, config, radius <= 0.0, now);
		// Simulate reservations so each retry has enough free space before it is queued.
		if (!waitingForSlot.isEmpty() && !freeSlots.isEmpty()) {
			List<TextureAtlasSprite> waiting = new ArrayList<>(waitingForSlot);
			waiting.sort(this::comparePriority);
			CompactFreeSlots free = freeSlots.copy();
			reserveRetries(free);
			for (TextureAtlasSprite sprite : waiting) {
				if (reserveSprite(free, sprite)) {
					retryIncoming.add(sprite);
					waitingForSlot.remove(sprite);
				}
			}
			retries = new ArrayList<>(retryIncoming);
			retries.sort(this::comparePriority);
			retryIncoming.clear();
			retryIncoming.addAll(retries);
		}
		freedSlots = 0;
		retier();
	}

	// Largest slot downscale the remap encoding and the atlas size allow.
	private int maxShift() {
		if (!SLOT_SCALING || !compact || isHybrid()) {
			return 0;
		}
		// The remap entry addresses 8192 units of (cell >> shift) texels per axis.
		int byHeight = 0;
		while (byHeight < 3 && height <= 8192 * (cell >> (byHeight + 1))) {
			byHeight++;
		}
		return Math.min(Math.min(byHeight, MAX_SHIFT_LIMIT), Integer.numberOfTrailingZeros(cell));
	}

	private int maxShiftFor(TextureAtlasSprite sprite) {
		int max = maxShift();
		int side = Math.min(sprite.contents().width(), sprite.contents().height());
		while (max > 0 && (side >> max) < MIN_SHIFTED_SIDE) {
			max--;
		}
		return max;
	}

	private int shiftFor(TextureAtlasSprite sprite, double blocks, int current, boolean resident) {
		int max = maxShiftFor(sprite);
		// The thresholds are tuned for 1024px sprites; a smaller texture needs its detail at proportionally larger distances.
		double distance = blocks * Math.max(sprite.contents().width(), sprite.contents().height()) / 1024.0;
		int wanted = shiftAt(distance, 0.0);
		if (resident && wanted > current) {
			wanted = Math.max(current, shiftAt(distance, -SHIFT_HYSTERESIS_BLOCKS));
		}
		return Math.min(max, wanted);
	}

	// Number of shift thresholds the distance has passed, with the thresholds moved by `offset` blocks.
	// Under VRAM pressure the thresholds shrink, so sprites drop to smaller slots sooner.
	private int shiftAt(double distance, double offset) {
		int shift = 0;
		while (shift < SHIFT_BLOCKS.length && distance >= SHIFT_BLOCKS[shift] * pressureScale - offset) {
			shift++;
		}
		return shift;
	}

	private static long detectGpuMemoryBytes() {
		long override = Long.getLong("atlasstream.vramMiB", -1L);
		if (override > 0) {
			return override * 1024L * 1024L;
		}
		try {
			if (GL.getCapabilities().GL_NVX_gpu_memory_info) {
				// GPU_MEMORY_INFO_DEDICATED_VIDMEM_NVX, in KiB.
				return GL11.glGetInteger(0x9047) * 1024L;
			}
		} catch (RuntimeException exception) {
			// No current GL context or capabilities: treat the memory as unknown.
		}
		return -1L;
	}

	// Budget for committed near-atlas memory: the configured limit, capped to a share of the GPU's dedicated memory.
	private long effectiveBudgetBytes(LodConfig config) {
		long budget = config.highResolutionCacheMiB() * 1024L * 1024L;
		long gpu = GPU_MEMORY_BYTES;
		return gpu > 0 ? Math.min(budget, (long) (gpu * BUDGET_GPU_FRACTION)) : budget;
	}

	// Tightens the distance thresholds while committed memory is over budget and relaxes them once it is well under.
	private void adjustPressure(LodConfig config, long now) {
		if (now - lastPressureAdjust < PRESSURE_ADJUST_NANOS) {
			return;
		}
		lastPressureAdjust = now;
		long budget = effectiveBudgetBytes(config);
		long committed = committedBytes();
		if (committed > budget) {
			pressureScale = Math.max(MIN_PRESSURE_SCALE, pressureScale * 0.92);
		} else if (committed < budget * 0.85) {
			pressureScale = Math.min(1.0, pressureScale * 1.04);
		}
	}

	private int initialShift(TextureAtlasSprite sprite) {
		Double distance = spriteDistance.get(sprite);
		if (distance == null || preferredSprites.contains(sprite)) {
			return 0;
		}
		return shiftFor(sprite, distance, 0, false);
	}

	// Render thread only. Moves sprites that went far into smaller slots and back to full size when they come close.
	private void retier() {
		if (maxShift() == 0 || closed || failed) {
			return;
		}
		List<TextureAtlasSprite> changes = new ArrayList<>();
		for (java.util.Map.Entry<TextureAtlasSprite, Geometry> entry : resident.entrySet()) {
			TextureAtlasSprite sprite = entry.getKey();
			if (!rescaling.contains(sprite) && desiredShift(sprite, entry.getValue()) != entry.getValue().shift) {
				changes.add(sprite);
			}
		}
		changes.sort(this::comparePriority);
		boolean visibleMissing = retryIncoming.stream().anyMatch(visibleSprites::contains)
			|| jobs.stream().anyMatch(job -> job.previous == null && visibleSprites.contains(job.sprite));
		// During this pass candidates can be removed or start rescaling, but cannot become newly eligible.
		Set<Long> unavailableGrowthSlots = new java.util.HashSet<>();
		for (TextureAtlasSprite sprite : changes) {
			if (rescaling.size() >= MAX_RESCALES_IN_FLIGHT) {
				break;
			}
			Geometry current = resident.get(sprite);
			if (current != null) {
				int desired = desiredShift(sprite, current);
				if (!visibleMissing || desired >= current.shift) {
					startRescale(sprite, current, desired, unavailableGrowthSlots);
				}
			}
		}
	}

	private int desiredShift(TextureAtlasSprite sprite, Geometry current) {
		Double distance = spriteDistance.get(sprite);
		if (distance == null) {
			return current.shift;
		}
		return preferredSprites.contains(sprite) ? 0 : shiftFor(sprite, distance, current.shift, true);
	}

	// Shrinking reuses the corner of the sprite's own slot, so it cannot fail; growing needs a free slot and is retried.
	private void startRescale(TextureAtlasSprite sprite, Geometry current, int shift, Set<Long> unavailableGrowthSlots) {
		boolean grow = shift < current.shift;
		Geometry target;
		String growthVictim = null;
		if (grow) {
			boolean logged = overflowLogged;
			int overflows = overflowCount;
			slotsFull = false;
			target = geometry(sprite, shift);
			if (target == null && slotsFull && !sprite.contents().isAnimated()) {
				growthVictim = makeRoomToGrow(sprite, current, shift, unavailableGrowthSlots);
				if (growthVictim != null) {
					target = geometry(sprite, shift);
				}
			}
			overflowLogged = logged;
			overflowCount = overflows;
			slotsFull = false;
			if (target == null) {
				return;
			}
		} else {
			int[] size = slotSize(current.width, current.height, current.padX, current.padY, shift);
			// A small slot elsewhere lets the old large slot return whole; otherwise shrink in place.
			int[] moved = !SHRINK_MOVES || CompactFreeSlots.isLarge(size[0], size[1]) ? null : freeSlots.allocate(size[0], size[1]);
			target = moved != null
				? new Geometry(moved[0], moved[1], current.width, current.height, current.padX, current.padY,
					current.bigX, current.bigY, size[0], size[1], shift)
				: new Geometry(current.x, current.y, current.width, current.height, current.padX, current.padY,
					current.bigX, current.bigY, size[0], size[1], shift);
		}
		boolean ownsSlot = target.x != current.x || target.y != current.y;
		try {
			Geometry geometry = target;
			FrameKey frame = lastFrame.getOrDefault(sprite, FIRST_FRAME);
			List<LevelData> albedoLevels = animationLevels(sprite, geometry, frame);
			Future<List<List<LevelData>>> pbr = submitPbr(sprite, geometry);
			rescaling.add(sprite);
			jobs.add(new Job(sprite, geometry, albedoLevels, pbr, current, growthVictim, frame));
		} catch (RuntimeException exception) {
			if (ownsSlot) {
				freeSlot(target);
			}
			AtlasStream.LOGGER.warn("Could not rescale near sprite {}: {}", sprite.contents().name(), exception.getMessage());
		}
	}

	// A preferred sprite stuck in a reduced slot would otherwise wait forever for a free full-size slot, so a
	// lower-priority resident that holds a large enough slot is evicted for it.
	private String makeRoomToGrow(TextureAtlasSprite sprite, Geometry current, int shift, Set<Long> unavailableGrowthSlots) {
		if (!preferredSprites.contains(sprite)) {
			return null;
		}
		int[] size = slotSize(current.width, current.height, current.padX, current.padY, shift);
		long slotKey = ((long) size[0] << 32) | size[1];
		if (visibleSprites.contains(sprite)) {
			slotKey ^= Long.MIN_VALUE;
		}
		if (unavailableGrowthSlots.contains(slotKey)) {
			growScansAvoided++;
			return null;
		}
		growEvictionAttempts++;
		TextureAtlasSprite victim = null;
		for (java.util.Map.Entry<TextureAtlasSprite, Geometry> entry : resident.entrySet()) {
			TextureAtlasSprite candidate = entry.getKey();
			Geometry g = entry.getValue();
			if (candidate == sprite || rescaling.contains(candidate)
					|| !CompactFreeSlots.canReuseReleasedSlot(g.slotW, g.slotH, size[0], size[1])
					|| !canEvictForGrowth(sprite, candidate)
					|| !visibilitySwapAvailable(sprite, candidate)) {
				continue;
			}
			if (victim == null || comparePriority(candidate, victim) > 0) {
				victim = candidate;
			}
		}
		if (victim == null) {
			unavailableGrowthSlots.add(slotKey);
			return null;
		}
		int previousBinding = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		try {
			evict(victim, null);
			recordVisibilitySwap(sprite, victim);
			growEvictions++;
			lastGrowEviction = sprite.contents().name() + " displaced " + victim.contents().name();
			checkGl("releasing sparse pages");
		} catch (IllegalStateException exception) {
			AtlasStream.LOGGER.error("Could not release near sprites", exception);
			failed = true;
			return null;
		} finally {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousBinding);
		}
		if (distanceOf(victim) != Double.MAX_VALUE) {
			requested.add(victim);
			waitingForSlot.add(victim);
		}
		return victim.contents().name().toString();
	}

	private Future<List<List<LevelData>>> submitPbr(TextureAtlasSprite sprite, Geometry geometry) {
		return executor.submit(() -> List.of(
			pbrLevels(sprite.contents().name(), "_n", DEFAULT_NORMAL, IrisPbrAtlasReducer::averageNormal, geometry),
			pbrLevels(sprite.contents().name(), "_s", DEFAULT_SPECULAR, IrisPbrAtlasReducer::averageSpecular, geometry)
		));
	}

	// Slot size in compact texels for a sprite stored at 1/2^shift of its layout size.
	private int[] slotSize(int w, int h, int padX, int padY, int shift) {
		int layoutW = Math.ceilDiv(w + 2 * padX, cell) * cell;
		int layoutH = Math.ceilDiv(h + 2 * padY, cell) * cell;
		return new int[] {
			Math.ceilDiv(Math.ceilDiv(layoutW, 1 << shift), cell) * cell,
			Math.ceilDiv(Math.ceilDiv(layoutH, 1 << shift), cell) * cell
		};
	}

	private double distanceOf(TextureAtlasSprite sprite) {
		return spriteDistance.getOrDefault(sprite, Double.MAX_VALUE);
	}

	private int comparePriority(TextureAtlasSprite first, TextureAtlasSprite second) {
		int visibility = CompactAtlasPriority.compareVisibility(visibleSprites.contains(first), visibleSprites.contains(second));
		if (visibility != 0) {
			return visibility;
		}
		return CompactAtlasPriority.compare(
			preferredSprites.contains(first), distanceOf(first),
			preferredSprites.contains(second), distanceOf(second)
		);
	}

	private boolean canEvictFor(TextureAtlasSprite waiting, TextureAtlasSprite victim) {
		if (visibleSprites.contains(victim)) {
			return false;
		}
		if (isVisibilitySwap(waiting, victim)) {
			return true;
		}
		boolean waitingPreferred = preferredSprites.contains(waiting);
		boolean victimPreferred = preferredSprites.contains(victim);
		if (CompactAtlasPriority.canEvict(
			waitingPreferred, distanceOf(waiting), victimPreferred, distanceOf(victim), PRESSURE_SWAP_MARGIN_BLOCKS
		)) {
			return true;
		}
		if (!waitingPreferred || !victimPreferred) {
			return false;
		}
		Long waitingTouched = lastTouched.get(waiting);
		Long victimTouched = lastTouched.get(victim);
		return waitingTouched != null && victimTouched != null
			&& CompactAtlasPriority.canEvictStaleTouched(waitingTouched, victimTouched, PREFERRED_STALE_NANOS);
	}

	private boolean isVisibilitySwap(TextureAtlasSprite incoming, TextureAtlasSprite victim) {
		return CompactAtlasPriority.canDisplaceOffscreen(
			visibleSprites.contains(incoming), visibleSprites.contains(victim), spriteDistance.containsKey(victim)
		);
	}

	private boolean visibilitySwapAvailable(TextureAtlasSprite incoming, TextureAtlasSprite victim) {
		return !isVisibilitySwap(incoming, victim) || visibilitySwapsThisRefresh < MAX_VISIBILITY_SWAPS_PER_REFRESH;
	}

	private void recordVisibilitySwap(TextureAtlasSprite incoming, TextureAtlasSprite victim) {
		if (isVisibilitySwap(incoming, victim)) {
			visibilitySwapsThisRefresh++;
			visibilitySwaps++;
		}
	}

	private boolean canEvictForGrowth(TextureAtlasSprite growing, TextureAtlasSprite victim) {
		if (visibleSprites.contains(victim)) {
			return false;
		}
		return isVisibilitySwap(growing, victim)
			|| CompactAtlasPriority.canEvictForGrowth(preferredSprites.contains(growing), preferredSprites.contains(victim));
	}

	// The compact slot size a sprite needs (as allocateSlot keys it), or -1 when it cannot be placed.
	private long slotKey(TextureAtlasSprite sprite) {
		return slotKey(sprite, initialShift(sprite));
	}

	private long slotKey(TextureAtlasSprite sprite, int shift) {
		int w = sprite.contents().width();
		int h = sprite.contents().height();
		int padX = Math.round(sprite.getU0() * bigWidth) - sprite.getX();
		int padY = Math.round(sprite.getV0() * bigHeight) - sprite.getY();
		if (w <= 0 || h <= 0 || padX < 0 || padY < 0) {
			return -1L;
		}
		int[] size = slotSize(w, h, padX, padY, shift);
		return ((long) size[0] << 32) | size[1];
	}

	private static boolean allocateFrom(CompactFreeSlots free, long key) {
		return key != -1L && free.allocate((int) (key >>> 32), (int) key) != null;
	}

	private boolean reserveSprite(CompactFreeSlots free, TextureAtlasSprite sprite) {
		int initial = initialShift(sprite);
		int max = sprite.contents().isAnimated() ? Math.max(initial, maxShiftFor(sprite)) : initial;
		return CompactSlotFallback.allocate(initial, max, shift -> allocateFrom(free, slotKey(sprite, shift))) >= 0;
	}

	private void reserveRetries(CompactFreeSlots free) {
		for (TextureAtlasSprite retry : retryIncoming) {
			reserveSprite(free, retry);
		}
	}

	// Under slot pressure, drop lower-priority sprites first. The distance margin prevents similarly near swaps.
	private void evictForWaitingSprites(Set<TextureAtlasSprite> needed, long now) {
		List<TextureAtlasSprite> waiting = new ArrayList<>(waitingForSlot);
		waiting.sort(this::comparePriority);
		List<TextureAtlasSprite> victims = new ArrayList<>(resident.keySet());
		victims.sort((first, second) -> comparePriority(second, first));
		int previousBinding = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		if (now - lastPressureLog > 5_000_000_000L && !waiting.isEmpty() && !victims.isEmpty()) {
			lastPressureLog = now;
			TextureAtlasSprite far = victims.get(0);
			TextureAtlasSprite near = waiting.get(0);
			AtlasStream.LOGGER.debug(
				"Slot pressure: nearest waiting {} at {} blocks ({}x{}), farthest resident {} at {} blocks, {} waiting, {} resident",
				near.contents().name(), (int) distanceOf(near), near.contents().width(), near.contents().height(),
				far.contents().name(), needed.contains(far) ? (int) distanceOf(far) : -1, waiting.size(), victims.size()
			);
		}
		long deadline = System.nanoTime() + PRESSURE_EVICT_BUDGET_NANOS;
		try {
			CompactFreeSlots free = freeSlots.copy();
			reserveRetries(free);
			Set<Long> releasedPages = new java.util.HashSet<>();
			int evictions = 0;
			for (TextureAtlasSprite sprite : waiting) {
				if (evictions >= MAX_PRESSURE_EVICTIONS_PER_REFRESH || System.nanoTime() >= deadline) {
					break;
				}
				long key = slotKey(sprite);
				if (reserveSprite(free, sprite)) {
					continue;
				}
				if (key == -1L) {
					continue;
				}
				int wantedWidth = (int) (key >>> 32);
				int wantedHeight = (int) key;
				TextureAtlasSprite victim = null;
				for (TextureAtlasSprite candidate : victims) {
					Geometry g = resident.get(candidate);
					if (g != null && !rescaling.contains(candidate)
							&& CompactFreeSlots.canReuseReleasedSlot(g.slotW, g.slotH, wantedWidth, wantedHeight)
							&& canEvictFor(sprite, candidate) && visibilitySwapAvailable(sprite, candidate)) {
						victim = candidate;
						break;
					}
				}
				if (victim == null) {
					continue;
				}
				Geometry geometry = resident.get(victim);
				free.releaseSlot(geometry.x, geometry.y, geometry.slotW, geometry.slotH);
				allocateFrom(free, key);
				evict(victim, releasedPages);
				recordVisibilitySwap(sprite, victim);
				if (needed.contains(victim)) {
					// Still wanted, but farther than the sprite taking its slot: queue it behind nearer ones
					// instead of letting the next refresh re-request it and win the slot back.
					requested.add(victim);
					waitingForSlot.add(victim);
				}
				evictions++;
			}
			uncommitReleased(releasedPages);
			checkGl("releasing sparse pages");
		} catch (IllegalStateException exception) {
			AtlasStream.LOGGER.error("Could not release near sprites", exception);
			failed = true;
		} finally {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousBinding);
		}
	}

	private long committedBytes() {
		return albedo.committedBytes + normal.committedBytes + specular.committedBytes;
	}

	// Frees sprites nothing has needed for a while. Normally only when over the cache budget; with the near
	// distance off there is no use for the atlas, so everything is released.
	private void evictUnneeded(Set<TextureAtlasSprite> needed, LodConfig config, boolean off, long now) {
		long budget = effectiveBudgetBytes(config);
		long committed = committedBytes();
		if (!off && committed <= budget) {
			return;
		}
		long target = off ? 0L : budget / 10 * 9;
		List<TextureAtlasSprite> victims = new ArrayList<>();
		for (TextureAtlasSprite sprite : resident.keySet()) {
			if (!needed.contains(sprite) && now - lastNeeded.getOrDefault(sprite, now) >= EVICT_GRACE_NANOS) {
				victims.add(sprite);
			}
		}
		if (victims.isEmpty()) {
			return;
		}
		victims.sort(java.util.Comparator.comparingLong(sprite -> lastNeeded.getOrDefault(sprite, now)));
		int previousBinding = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		long deadline = System.nanoTime() + EVICT_BUDGET_NANOS;
		try {
			for (int i = 0; i < victims.size() && i < MAX_EVICTIONS_PER_REFRESH && (off || committedBytes() > target); i++) {
				evict(victims.get(i), null);
				if (System.nanoTime() >= deadline) {
					break;
				}
			}
			checkGl("releasing sparse pages");
		} catch (IllegalStateException exception) {
			AtlasStream.LOGGER.error("Could not release near sprites", exception);
			failed = true;
		} finally {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousBinding);
		}
	}

	private void evict(TextureAtlasSprite sprite, Set<Long> releasedPages) {
		long[] pages = pagesBySprite.remove(sprite);
		Geometry evicted = resident.remove(sprite);
		if (compact && evicted != null) {
			writeRemap(evicted, false);
			freeSlot(evicted);
			freedSlots++;
		}
		if (evicted != null) {
			RESIDENCY_REVISION.incrementAndGet();
		}
		lastFrame.remove(sprite);
		pendingFrames.remove(sprite);
		PreparedFrame prepared = preparing.remove(sprite);
		if (prepared != null) {
			prepared.levels.cancel(false);
		}
		lastNeeded.remove(sprite);
		rescaling.remove(sprite);
		requested.remove(sprite);
		residentSprites--;
		evictedSprites++;
		if (pages == null) {
			return;
		}
		long[] unreferenced = SparsePageRuns.releaseReferences(pageRefs, pages);
		if (unreferenced.length == 0) {
			return;
		}
		if (releasedPages != null) {
			for (long key : unreferenced) {
				releasedPages.add(key);
			}
		} else {
			uncommit(albedo, unreferenced);
			uncommit(normal, unreferenced);
			uncommit(specular, unreferenced);
		}
	}

	private void uncommitReleased(Set<Long> releasedPages) {
		if (releasedPages.isEmpty()) {
			return;
		}
		long[] pages = releasedPages.stream().mapToLong(Long::longValue).toArray();
		uncommit(albedo, pages);
		uncommit(normal, pages);
		uncommit(specular, pages);
	}

	private void uncommit(Layer layer, long[] keys) {
		long[] committed = SparsePageRuns.takeCommitted(layer.committedPages, keys);
		if (committed.length == 0) {
			return;
		}
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, layer.id);
		List<SparsePageRuns.Rectangle> rectangles = SparsePageRuns.rectangles(committed);
		if (LodPerformanceStats.isRecording()) {
			LodPerformanceStats.recordNearDecommit(committed.length, rectangles.size());
		}
		for (SparsePageRuns.Rectangle rect : rectangles) {
			int x = rect.x() * PAGE;
			int y = rect.y() * PAGE;
			int commitWidth = Math.min(rect.width() * PAGE, Math.max(1, width >> rect.level()) - x);
			int commitHeight = Math.min(rect.height() * PAGE, Math.max(1, height >> rect.level()) - y);
			ARBSparseTexture.glTexPageCommitmentARB(
				GL11.GL_TEXTURE_2D, rect.level(), x, y, 0, commitWidth, commitHeight, 1, false
			);
			layer.committedBytes -= (long) commitWidth * commitHeight * 4;
		}
	}

	private long[] pageKeys(List<LevelData> levels) {
		Set<Long> keys = new java.util.HashSet<>();
		for (LevelData data : levels) {
			int levelWidth = Math.max(1, width >> data.level);
			int levelHeight = Math.max(1, height >> data.level);
			int lastPageX = Math.min(levelWidth - 1, data.x + data.width - 1) / PAGE;
			int lastPageY = Math.min(levelHeight - 1, data.y + data.height - 1) / PAGE;
			for (int pageY = data.y / PAGE; pageY <= lastPageY; pageY++) {
				for (int pageX = data.x / PAGE; pageX <= lastPageX; pageX++) {
					keys.add(((long) data.level << 48) | ((long) pageX << 24) | pageY);
				}
			}
		}
		return keys.stream().mapToLong(Long::longValue).toArray();
	}

	// Render thread only.
	void service() {
		if (closed || failed) {
			return;
		}
		if (activeRefreshTicks-- <= 0) {
			activeRefreshTicks = waitingForSlot.isEmpty() ? 3 : 1;
			boolean recording = LodPerformanceStats.isRecording();
			long start = recording ? System.nanoTime() : 0;
			refreshSprites();
			if (recording) {
				LodPerformanceStats.recordNearRefresh(System.nanoTime() - start);
			}
		}
		// Until the first sprites around the camera are resident the near terrain is drawn from the reduced atlas,
		// so catch up faster than the steady-state limits allow.
		int newJobLimit = warm && waitingForSlot.isEmpty() ? MAX_NEW_JOBS_PER_TICK : MAX_NEW_JOBS_PER_TICK * 4;
		int uploadLimit = warm && waitingForSlot.isEmpty() ? MAX_UPLOADS_PER_TICK : MAX_UPLOADS_PER_TICK * 4;
		if (compact) {
			compactPending.drainFrom(incoming);
		}
		long prepareStart = compact ? System.nanoTime() : 0;
		for (int started = 0; started < newJobLimit; started++) {
			if (compact && !StreamingWorkBudget.canContinue(
					started, newJobLimit, System.nanoTime() - prepareStart, COMPACT_PREPARE_BUDGET_NANOS)) {
				break;
			}
			TextureAtlasSprite sprite;
			if (compact) {
				TextureAtlasSprite retry = retryIncoming.peek();
				TextureAtlasSprite pending = compactPending.peek(this::comparePriority);
				sprite = retry != null && (pending == null || comparePriority(retry, pending) <= 0)
					? retryIncoming.poll() : compactPending.poll(this::comparePriority);
			} else {
				sprite = retryIncoming.poll();
				if (sprite == null) {
					sprite = incoming.poll();
				}
			}
			if (sprite == null) {
				break;
			}
			boolean recording = LodPerformanceStats.isRecording();
			long start = recording ? System.nanoTime() : 0;
			startJob(sprite);
			if (recording) {
				LodPerformanceStats.recordNearPrepare(System.nanoTime() - start);
			}
		}
		int uploads = 0;
		long uploadStart = compact ? System.nanoTime() : 0;
		if (compact) {
			jobs.sort((first, second) -> comparePriority(first.sprite, second.sprite));
		}
		Iterator<Job> iterator = jobs.iterator();
		while (iterator.hasNext() && uploads < uploadLimit) {
			if (compact && !StreamingWorkBudget.canContinue(
					uploads, uploadLimit, System.nanoTime() - uploadStart, COMPACT_UPLOAD_BUDGET_NANOS)) {
				break;
			}
			Job job = iterator.next();
			if (!job.pbr.isDone()) {
				continue;
			}
			iterator.remove();
			uploads++;
			boolean recording = LodPerformanceStats.isRecording();
			long start = recording ? System.nanoTime() : 0;
			finishJob(job);
			if (recording) {
				LodPerformanceStats.recordNearUpload(System.nanoTime() - start);
			}
			if (failed) {
				return;
			}
		}
		flushAnimations();
		if (!warm) {
			long age = System.nanoTime() - createdNanos;
			boolean drained = incoming.isEmpty() && compactPending.isEmpty() && retryIncoming.isEmpty()
				&& jobs.isEmpty() && !requested.isEmpty();
			if ((drained && age >= WARM_MIN_NANOS) || age >= WARM_MAX_NANOS) {
				warm = true;
			}
		}
	}

	// False until the sprites needed around the camera have streamed in after creation, so near sections are drawn
	// from the reduced atlas instead of showing unpopulated (black) pages.
	boolean isWarm() {
		return warm || isHybrid();
	}

	// Render thread only. Queues the albedo re-upload for a resident animated sprite whose displayed frame changed.
	// PBR maps keep frame 0. Queued work is drained under a time budget in service().
	void animate(TextureAtlasSprite sprite, int frameIndex, int nextFrameIndex, float nextWeight) {
		if (closed || failed || !resident.containsKey(sprite)) {
			return;
		}
		if (!activeSprites.contains(sprite)) {
			pendingFrames.remove(sprite);
			return;
		}
		pendingFrames.put(sprite, new FrameKey(frameIndex, nextFrameIndex, nextWeight));
	}

	// The CPU work (frame copy, padding, blending, channel swizzle) runs on worker threads;
	// the render thread only uploads finished frames.
	private void flushAnimations() {
		Iterator<java.util.Map.Entry<TextureAtlasSprite, FrameKey>> wanted = pendingFrames.entrySet().iterator();
		while (wanted.hasNext() && preparing.size() < MAX_ANIMATIONS_IN_FLIGHT) {
			java.util.Map.Entry<TextureAtlasSprite, FrameKey> entry = wanted.next();
			TextureAtlasSprite sprite = entry.getKey();
			FrameKey key = entry.getValue();
			if (preparing.containsKey(sprite)) {
				continue;
			}
			wanted.remove();
			if (key.equals(lastFrame.getOrDefault(sprite, FIRST_FRAME))) {
				continue;
			}
			Geometry geometry = resident.get(sprite);
			preparing.put(sprite, new PreparedFrame(key, geometry,
				executor.submit(() -> animationLevels(sprite, geometry, key))));
		}

		List<List<LevelData>> batch = new ArrayList<>();
		try {
			Iterator<java.util.Map.Entry<TextureAtlasSprite, PreparedFrame>> ready = preparing.entrySet().iterator();
			while (ready.hasNext() && batch.size() < MAX_ANIMATION_UPLOADS_PER_TICK) {
				java.util.Map.Entry<TextureAtlasSprite, PreparedFrame> entry = ready.next();
				if (!entry.getValue().levels.isDone()) {
					continue;
				}
				ready.remove();
				if (!isCurrentAnimationGeometry(entry.getValue().geometry, resident.get(entry.getKey()))) {
					staleAnimationFrames++;
					continue;
				}
				batch.add(entry.getValue().levels.get());
				lastFrame.put(entry.getKey(), entry.getValue().key);
			}
			if (!batch.isEmpty()) {
				writeAll(albedo, batch);
					uploadedThisWindow += batch.size();
				}
			} catch (java.util.concurrent.ExecutionException | InterruptedException | RuntimeException exception) {
				AtlasStream.LOGGER.error("Could not animate near sprites", exception);
				if (exception instanceof IllegalStateException) {
					failed = true;
				}
			}
			int backlog = preparing.size();
			for (TextureAtlasSprite sprite : pendingFrames.keySet()) {
				if (!preparing.containsKey(sprite)) {
					backlog++;
				}
			}
			averageBacklog += (backlog - averageBacklog) * 0.05;
			peakBacklog = Math.max(peakBacklog, backlog);
			if (++windowTicks >= 20) {
				uploadsPerSecond = uploadedThisWindow;
				displayedPeak = peakBacklog;
				uploadedThisWindow = 0;
				peakBacklog = 0;
				windowTicks = 0;
			}
	}

	static boolean isCurrentAnimationGeometry(Object prepared, Object current) {
		return current != null && prepared == current;
	}

	private List<LevelData> animationLevels(TextureAtlasSprite sprite, Geometry geometry, FrameKey key) {
		List<LevelData> current = albedoLevels(sprite, geometry, key.frame);
		return key.weight > 0.0F
			? blend(current, albedoLevels(sprite, geometry, key.nextFrame), key.weight)
			: current;
	}

	private static List<LevelData> blend(List<LevelData> current, List<LevelData> next, float weight) {
		List<LevelData> blended = new ArrayList<>(current.size());
		for (int level = 0; level < current.size(); level++) {
			LevelData a = current.get(level);
			LevelData b = next.get(level);
			int[] out = new int[a.argb.length];
			for (int i = 0; i < out.length; i++) {
				int first = a.argb[i];
				int second = b.argb[i];
				int result = 0;
				for (int shift = 0; shift < 32; shift += 8) {
					int from = (first >>> shift) & 0xFF;
					int to = (second >>> shift) & 0xFF;
					result |= Math.round(from + (to - from) * weight) << shift;
				}
				out[i] = result;
			}
			blended.add(new LevelData(a.level, a.x, a.y, a.width, a.height, out));
		}
		return blended;
	}

	private String slotSizeSummary() {
		java.util.TreeMap<Long, int[]> residentBySize = new java.util.TreeMap<>();
		for (Geometry g : resident.values()) {
			residentBySize.computeIfAbsent(((long) g.slotW << 32) | g.slotH, k -> new int[1])[0]++;
		}
		java.util.TreeMap<Long, int[]> waitingBySize = new java.util.TreeMap<>();
		for (TextureAtlasSprite sprite : waitingForSlot) {
			waitingBySize.computeIfAbsent(slotKey(sprite), k -> new int[1])[0]++;
		}
		return "resident " + formatSizes(residentBySize) + "; waiting " + formatSizes(waitingBySize);
	}

	private static String formatSizes(java.util.Map<Long, int[]> bySize) {
		StringBuilder out = new StringBuilder();
		long totalArea = 0;
		for (java.util.Map.Entry<Long, int[]> entry : bySize.entrySet()) {
			long w = entry.getKey() >>> 32;
			long h = entry.getKey() & 0xFFFFFFFFL;
			totalArea += w * h * entry.getValue()[0];
		}
		for (java.util.Map.Entry<Long, int[]> entry : bySize.entrySet()) {
			long w = entry.getKey() >>> 32;
			long h = entry.getKey() & 0xFFFFFFFFL;
			long area = w * h * entry.getValue()[0];
			if (out.length() > 0) {
				out.append(", ");
			}
			out.append(entry.getValue()[0]).append("x").append(w).append("x").append(h)
				.append(" (").append(totalArea == 0 ? 0 : Math.round(100.0 * area / totalArea)).append("%)");
		}
		return out.length() == 0 ? "none" : out.toString();
	}

	private String tierSummary() {
		int[] counts = new int[4];
		for (Geometry g : resident.values()) {
			counts[Math.min(counts.length - 1, g.shift)]++;
		}
		return "slot scale counts 1x/2x/4x/8x smaller " + counts[0] + "/" + counts[1] + "/" + counts[2] + "/" + counts[3];
	}

	public List<String> debugLines() {
		List<String> lines = new ArrayList<>(baseDebugLines());
		lines.add(fullSizeSummary());
		lines.addAll(mipBrightnessLines());
		return lines;
	}

	public String growthDebugLine() {
		return "Near growth eviction (since atlas creation): " + growEvictionAttempts + " scans, "
			+ growScansAvoided + " repeated scans avoided, " + growEvictions + " evictions, "
			+ growsAfterEviction + " completed grows; last eviction: "
			+ lastGrowEviction + "; last completed: " + lastGrowAfterEviction
			+ "; visibility priority " + (VISIBILITY_PRIORITY ? "on" : "off") + ", swaps: " + visibilitySwaps;
	}

	// Which sprites still hold full-size large slots: preferred ones, or bucketed by distance in blocks.
	private String fullSizeSummary() {
		int preferred = 0;
		int unknown = 0;
		int[] buckets = new int[6];
		double[] limits = {4, 8, 14, 28, 56};
		for (java.util.Map.Entry<TextureAtlasSprite, Geometry> entry : resident.entrySet()) {
			Geometry g = entry.getValue();
			if (g.shift != 0 || Math.min(g.slotW, g.slotH) < 512) {
				continue;
			}
			TextureAtlasSprite sprite = entry.getKey();
			Double distance = spriteDistance.get(sprite);
			if (preferredSprites.contains(sprite)) {
				preferred++;
			} else if (distance == null) {
				unknown++;
			} else {
				int bucket = 0;
				while (bucket < limits.length && distance >= limits[bucket]) {
					bucket++;
				}
				buckets[bucket]++;
			}
		}
		long slotTexels = 0;
		for (Geometry g : resident.values()) {
			slotTexels += (long) g.slotW * g.slotH;
		}
		// Three layers, 4 bytes per texel, about 4/3 for the mip chain.
		double expectedMiB = slotTexels * 3.0 * 4.0 * 4.0 / 3.0 / (1024.0 * 1024.0);
		return "Near resident slots hold about " + String.format(java.util.Locale.ROOT, "%.0f MiB", expectedMiB)
			+ " of texels; full-size large slots: " + preferred + " preferred, " + unknown + " without distance; by blocks <4/<8/<14/<28/<56/more "
			+ buckets[0] + "/" + buckets[1] + "/" + buckets[2] + "/" + buckets[3] + "/" + buckets[4] + "/" + buckets[5];
	}

	// Average brightness of each stored mip level for resident sprites matching -Datlasstream.mipProbe.
	private List<String> mipBrightnessLines() {
		String probe = System.getProperty("atlasstream.mipProbe", "packed_mud");
		List<String> lines = new ArrayList<>();
		for (java.util.Map.Entry<TextureAtlasSprite, Geometry> entry : resident.entrySet()) {
			TextureAtlasSprite sprite = entry.getKey();
			if (!sprite.contents().name().getPath().contains(probe) || lines.size() >= 3) {
				continue;
			}
			NativeImage[] mips = ((SpriteContentsAccessor) sprite.contents()).atlasStream$getMipImages();
			StringBuilder line = new StringBuilder("Near mip brightness " + sprite.contents().name() + " shift "
				+ entry.getValue().shift + " (" + mips.length + " stored levels):");
			for (int level = 0; level < mips.length; level++) {
				NativeImage image = mips[level];
				long sum = 0;
				long count = 0;
				for (int y = 0; y < image.getHeight(); y++) {
					for (int x = 0; x < image.getWidth(); x++) {
						int pixel = image.getPixel(x, y);
						if (((pixel >>> 24) & 0xFF) != 0) {
							sum += ((pixel >> 16) & 0xFF) + ((pixel >> 8) & 0xFF) + (pixel & 0xFF);
							count++;
						}
					}
				}
				line.append(String.format(java.util.Locale.ROOT, " L%d=%.2f", level, count == 0 ? 0.0 : sum / (3.0 * count)));
			}
			lines.add(line.toString());
		}
		return lines;
	}

	private List<String> baseDebugLines() {
		long bytes = committedBytes();
		return List.of(
			"Near slot sizes: " + slotSizeSummary(),
			"Near sparse atlas" + (isHybrid() ? " (experimental hybrid)" : "") + ": "
				+ residentSprites + " sprites resident, " + (jobs.size() + incoming.size() + compactPending.size() + retryIncoming.size())
				+ " pending, " + evictedSprites + " evicted, " + failedSprites + " failed, " + waitingForSlot.size() + " waiting for a slot, " + overflowCount + " slot overflows",
			"Near animation: " + activeSprites.size() + " sprites active, " + uploadsPerSecond + " uploads/s, backlog avg "
				+ String.format(java.util.Locale.ROOT, "%.0f", averageBacklog) + " peak " + displayedPeak
				+ ", " + animatedFallbacks + " reduced-slot fallback attempts, " + staleAnimationFrames + " stale frames discarded",
			"Near slot scaling: " + (maxShift() > 0
				? tierSummary() + ", " + rescaledUp + " grown, " + rescaledDown + " shrunk, "
					+ rescaling.size() + " in flight (1/2 size beyond " + SHIFT_BLOCKS[0] + " blocks, 1/4 beyond " + SHIFT_BLOCKS[1] + ", 1/8 beyond " + SHIFT_BLOCKS[2] + ")"
				: "off (-Datlasstream.nearSlotScaling=false)"),
			"Near committed VRAM: " + String.format(java.util.Locale.ROOT, "%.1f MiB", bytes / (1024.0 * 1024.0))
				+ " / budget " + effectiveBudgetBytes(AtlasStreamClient.getConfig()) / (1024 * 1024) + " MiB (GPU "
				+ (GPU_MEMORY_BYTES > 0 ? GPU_MEMORY_BYTES / (1024 * 1024) + " MiB" : "unknown") + ", thresholds x"
				+ String.format(java.util.Locale.ROOT, "%.2f", pressureScale) + ")"
				+ (failed ? " (disabled after an error)" : "")
		);
	}

	String animationDebugLine(TextureAtlasSprite sprite) {
		PreparedFrame prepared = preparing.get(sprite);
		return "Near: resident=" + resident.containsKey(sprite)
			+ ", active=" + activeSprites.contains(sprite)
			+ ", last=" + lastFrame.get(sprite)
			+ ", pending=" + pendingFrames.get(sprite)
			+ ", preparing=" + (prepared == null ? "none" : prepared.key() + " (done=" + prepared.levels().isDone() + ")");
	}

	public List<String> sectionDebugLines(String label, int x, int y, int z) {
		List<String> lines = new ArrayList<>();
		String section = label + " section " + x + "," + y + "," + z;
		if (!compact) {
			lines.add(section + ": atlas is not compact; section residency does not gate rendering.");
			return lines;
		}
		Set<TextureAtlasSprite> recorded = sectionSprites.get(SodiumChunkMeshPriority.packSection(x, y, z));
		if (recorded == null) {
			lines.add(section + ": no sprite usage recorded; near-atlas section "
				+ (isHybrid() ? "resolved by hybrid fallback." : "unresolved (uses low atlas)."));
			return lines;
		}
		List<TextureAtlasSprite> missing = new ArrayList<>();
		for (TextureAtlasSprite sprite : recorded) {
			if (!resident.containsKey(sprite)) {
				missing.add(sprite);
			}
		}
		missing.sort(java.util.Comparator.comparing(sprite -> sprite.contents().name().toString()));
		lines.add(section + ": " + recorded.size() + " recorded sprites, " + missing.size()
			+ " not resident; atlas " + (warm ? "warm" : "warming")
			+ (sectionResolved(SodiumChunkMeshPriority.packSection(x, y, z))
				? "; near-atlas section resolved." : "; near-atlas section unresolved (uses low atlas)."));
		List<TextureAtlasSprite> grown = new ArrayList<>();
		for (TextureAtlasSprite sprite : recorded) {
			if (growthVictims.containsKey(sprite)) {
				grown.add(sprite);
			}
		}
		grown.sort(java.util.Comparator.comparing(sprite -> sprite.contents().name().toString()));
		for (int i = 0; i < Math.min(grown.size(), 10); i++) {
			TextureAtlasSprite sprite = grown.get(i);
			Geometry current = resident.get(sprite);
			lines.add("  " + sprite.contents().name() + ": grew after displacing " + growthVictims.get(sprite)
				+ "; current " + (current == null ? "not resident" : "1/" + (1 << current.shift) + " size"));
		}
		if (grown.size() > 10) {
			lines.add("  " + (grown.size() - 10) + " additional sprites grew after eviction.");
		}
		int limit = Math.min(missing.size(), 20);
		for (int i = 0; i < limit; i++) {
			TextureAtlasSprite sprite = missing.get(i);
			long key = slotKey(sprite);
			int wantedWidth = (int) (key >>> 32);
			int wantedHeight = (int) key;
			int freeCount = key == -1L ? 0 : freeSlots.countFitting(wantedWidth, wantedHeight);
			int compatible = 0;
			int eligible = 0;
			double waitingDistance = distanceOf(sprite);
			for (var entry : resident.entrySet()) {
				Geometry g = entry.getValue();
				if (key != -1L && CompactFreeSlots.canReuseReleasedSlot(g.slotW, g.slotH, wantedWidth, wantedHeight)) {
					compatible++;
					if (!rescaling.contains(entry.getKey()) && canEvictFor(sprite, entry.getKey())) {
						eligible++;
					}
				}
			}
			String state = waitingForSlot.contains(sprite) ? "waiting"
				: jobs.stream().anyMatch(job -> job.sprite == sprite) ? "upload pending"
				: retryIncoming.contains(sprite) || compactPending.contains(sprite) || incoming.contains(sprite) ? "queued"
				: requested.contains(sprite) ? "requested, not queued" : "not requested";
			lines.add("  " + sprite.contents().name() + ": " + state + ", slot "
				+ (key == -1L ? "invalid" : (key >>> 32) + "x" + (key & 0xFFFFFFFFL))
				+ ", distance " + formatDistance(waitingDistance)
				+ (preferredSprites.contains(sprite) ? ", preferred" : "")
				+ (visibleSprites.contains(sprite) ? ", visible/recent section" : "")
				+ ", fitting free rectangles " + freeCount + ", fitting residents " + compatible + ", eligible victims " + eligible);
		}
		if (missing.size() > limit) {
			lines.add("  " + (missing.size() - limit) + " additional missing sprites omitted.");
		}
		List<TextureAtlasSprite> shrunk = new ArrayList<>();
		for (TextureAtlasSprite sprite : recorded) {
			Geometry g = resident.get(sprite);
			if (g != null && g.shift > 0) {
				shrunk.add(sprite);
			}
		}
		shrunk.sort(java.util.Comparator.comparing(sprite -> sprite.contents().name().toString()));
		if (!shrunk.isEmpty()) {
			lines.add("  " + shrunk.size() + " resident sprites are in reduced slots (pressure thresholds x"
				+ String.format(java.util.Locale.ROOT, "%.2f", pressureScale) + "):");
			for (int i = 0; i < Math.min(shrunk.size(), 20); i++) {
				TextureAtlasSprite sprite = shrunk.get(i);
				Geometry g = resident.get(sprite);
				lines.add("  " + sprite.contents().name() + ": slot " + g.slotW + "x" + g.slotH + ", 1/" + (1 << g.shift)
					+ " size, distance " + formatDistance(distanceOf(sprite))
					+ (preferredSprites.contains(sprite) ? ", preferred" : "")
					+ (visibleSprites.contains(sprite) ? ", visible/recent section" : ""));
			}
		}
		return lines;
	}

	private static String formatDistance(double distance) {
		return Double.isFinite(distance) && distance != Double.MAX_VALUE
			? String.format(java.util.Locale.ROOT, "%.1f", distance) : "not in recent demand";
	}

	public List<String> spriteAlphaDebugLines(TextureAtlasSprite sprite) throws IOException {
		List<String> lines = new ArrayList<>();
		Geometry geometry = resident.get(sprite);
		lines.add(sprite.contents().name() + ": " + (compact ? "compact" : "layout-preserving")
			+ (isHybrid() ? " hybrid" : "") + ", " + (geometry == null ? "not resident" : "resident")
			+ ", source layout " + sprite.contents().width() + "x" + sprite.contents().height() + ".");
		if (geometry == null) {
			lines.add("No GPU slot to inspect. Use /atlasstream near-debug while targeting the block to check section residency.");
			return lines;
		}
		if (sprite.contents().isAnimated() || geometry.shift != 0) {
			throw new IllegalStateException("Sprite alpha readback supports only static sprites stored at full size");
		}
		if (!GL.getCapabilities().OpenGL30) {
			throw new IllegalStateException("OpenGL 3.0 framebuffer support is required for sprite alpha readback");
		}
		Identifier name = sprite.contents().name();
		Identifier resourceId = Identifier.fromNamespaceAndPath(name.getNamespace(), "textures/" + name.getPath() + ".png");
		Resource resource = resourceManager.getResource(resourceId)
			.orElseThrow(() -> new IOException("Source texture not found: " + resourceId));
		NativeImage[] mips = ((SpriteContentsAccessor) sprite.contents()).atlasStream$getMipImages();
		List<LevelData> expectedLevels = albedoLevels(sprite, geometry, 0);
		int preexistingError = GL11.glGetError();
		if (preexistingError != GL11.GL_NO_ERROR) {
			throw new IllegalStateException("Pre-existing OpenGL error " + preexistingError + " before alpha readback");
		}
		int packBuffer = GL11.glGetInteger(GL21.GL_PIXEL_PACK_BUFFER_BINDING);
		int alignment = GL11.glGetInteger(GL11.GL_PACK_ALIGNMENT);
		int rowLength = GL11.glGetInteger(GL11.GL_PACK_ROW_LENGTH);
		int skipPixels = GL11.glGetInteger(GL11.GL_PACK_SKIP_PIXELS);
		int skipRows = GL11.glGetInteger(GL11.GL_PACK_SKIP_ROWS);
		int imageHeight = GL11.glGetInteger(GL12.GL_PACK_IMAGE_HEIGHT);
		int skipImages = GL11.glGetInteger(GL12.GL_PACK_SKIP_IMAGES);
		int readFramebuffer = GL11.glGetInteger(GL30.GL_READ_FRAMEBUFFER_BINDING);
		int framebuffer = 0;
		ByteBuffer pixel = MemoryUtil.memAlloc(4);
		try (InputStream input = resource.open(); NativeImage original = NativeImage.read(input)) {
			if (original.getWidth() != geometry.width || original.getHeight() != geometry.height
					|| mips[0].getWidth() != geometry.width || mips[0].getHeight() != geometry.height) {
				throw new IllegalStateException("Source, mip and sprite dimensions do not match");
			}
			GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, 0);
			GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, 1);
			GL11.glPixelStorei(GL11.GL_PACK_ROW_LENGTH, 0);
			GL11.glPixelStorei(GL11.GL_PACK_SKIP_PIXELS, 0);
			GL11.glPixelStorei(GL11.GL_PACK_SKIP_ROWS, 0);
			GL11.glPixelStorei(GL12.GL_PACK_IMAGE_HEIGHT, 0);
			GL11.glPixelStorei(GL12.GL_PACK_SKIP_IMAGES, 0);
			framebuffer = GL30.glGenFramebuffers();
			if (framebuffer == 0) {
				throw new IllegalStateException("Could not create framebuffer for sprite alpha readback");
			}
			GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, framebuffer);
			GL11.glReadBuffer(GL30.GL_COLOR_ATTACHMENT0);
			int[][] points = {{0, 0}, {3, 0}, {0, 3}, {3, 3}, {1, 1}};
			lines.add("Alpha at four inset corners and an interior point; source / CPU mip / expected upload / GPU (0-255).");
			for (int level = 0; level < Math.min(mipLevels, mips.length); level++) {
				GL30.glFramebufferTexture2D(GL30.GL_READ_FRAMEBUFFER, GL30.GL_COLOR_ATTACHMENT0,
					GL11.GL_TEXTURE_2D, albedo.id, level);
				int status = GL30.glCheckFramebufferStatus(GL30.GL_READ_FRAMEBUFFER);
				if (status != GL30.GL_FRAMEBUFFER_COMPLETE) {
					throw new IllegalStateException("Incomplete framebuffer for sprite mip " + level + ": " + status);
				}
				NativeImage image = mips[level];
				int sw = Math.max(1, geometry.width >> level);
				int sh = Math.max(1, geometry.height >> level);
				int qw = Math.max(sw, Math.max(1, (geometry.width + 2 * geometry.padX) >> level));
				int qh = Math.max(sh, Math.max(1, (geometry.height + 2 * geometry.padY) >> level));
				int padX = (qw - sw) / 2;
				int padY = (qh - sh) / 2;
				StringBuilder line = new StringBuilder("  mip " + level + ":");
				for (int[] point : points) {
					int x = (int) ((long) (sw - 1) * (2 * point[0] + 1) / 8);
					int y = (int) ((long) (sh - 1) * (2 * point[1] + 1) / 8);
					int sourceX = Math.min(original.getWidth() - 1, (int) (((long) x * 2 + 1) * geometry.width / (2L * sw)));
					int sourceY = Math.min(original.getHeight() - 1, (int) (((long) y * 2 + 1) * geometry.height / (2L * sh)));
					pixel.clear();
					GL11.glReadPixels((geometry.x >> level) + padX + x,
						(geometry.y >> level) + padY + y, 1, 1, GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, pixel);
					int error = GL11.glGetError();
					if (error != GL11.GL_NO_ERROR) {
						throw new IllegalStateException("OpenGL error " + error + " reading sprite mip " + level);
					}
					int gpu = pixel.get(3) & 255;
					int expected = expectedLevels.get(level).argb[(y + padY) * qw + x] >>> 24;
					line.append(' ').append(original.getPixel(sourceX, sourceY) >>> 24)
						.append('/').append(image.getPixel(x, y) >>> 24)
						.append('/').append(expected).append('/').append(gpu);
				}
				lines.add(line.toString());
			}
			int error = GL11.glGetError();
			if (error != GL11.GL_NO_ERROR) {
				throw new IllegalStateException("OpenGL error " + error + " during sprite alpha readback");
			}
		} finally {
			MemoryUtil.memFree(pixel);
			GL30.glBindFramebuffer(GL30.GL_READ_FRAMEBUFFER, readFramebuffer);
			if (framebuffer != 0) {
				GL30.glDeleteFramebuffers(framebuffer);
			}
			GL11.glPixelStorei(GL11.GL_PACK_ALIGNMENT, alignment);
			GL11.glPixelStorei(GL11.GL_PACK_ROW_LENGTH, rowLength);
			GL11.glPixelStorei(GL11.GL_PACK_SKIP_PIXELS, skipPixels);
			GL11.glPixelStorei(GL11.GL_PACK_SKIP_ROWS, skipRows);
			GL11.glPixelStorei(GL12.GL_PACK_IMAGE_HEIGHT, imageHeight);
			GL11.glPixelStorei(GL12.GL_PACK_SKIP_IMAGES, skipImages);
			GL15.glBindBuffer(GL21.GL_PIXEL_PACK_BUFFER, packBuffer);
		}
		return lines;
	}

	private void startJob(TextureAtlasSprite sprite) {
		int initial = initialShift(sprite);
		int max = sprite.contents().isAnimated() ? Math.max(initial, maxShiftFor(sprite)) : initial;
		Geometry[] allocated = new Geometry[1];
		int shift = CompactSlotFallback.allocate(initial, max, candidate -> {
			slotsFull = false;
			allocated[0] = geometry(sprite, candidate);
			return allocated[0] != null || !slotsFull;
		});
		Geometry geometry = allocated[0];
		if (geometry == null) {
			if (slotsFull) {
				slotsFull = false;
				overflowCount++;
				if (!overflowLogged) {
					overflowLogged = true;
					int[] size = slotSize(sprite.contents().width(), sprite.contents().height(),
						Math.round(sprite.getU0() * bigWidth) - sprite.getX(),
						Math.round(sprite.getV0() * bigHeight) - sprite.getY(), initial);
					AtlasStream.LOGGER.warn(
						"The compact near atlas ({}x{}) is full placing {} (slot {}x{}); {} resident sprites, {} waiting. Further events are counted in the near-atlas stats",
						width, height, sprite.contents().name(), size[0], size[1], resident.size(), waitingForSlot.size()
					);
				}
				waitingForSlot.add(sprite);
			} else {
				failedSprites++;
				if (failedSprites <= 20) {
					AtlasStream.LOGGER.warn(
						"Near atlas cannot place sprite {} ({}x{} at {},{} in the {}x{} layout, u0/v0 {}/{})",
						sprite.contents().name(), sprite.contents().width(), sprite.contents().height(),
						sprite.getX(), sprite.getY(), bigWidth, bigHeight, sprite.getU0(), sprite.getV0()
					);
				}
			}
			return;
		}
		if (shift > initial) {
			animatedFallbacks++;
		}
		try {
			List<LevelData> albedoLevels = albedoLevels(sprite, geometry, 0);
			jobs.add(new Job(sprite, geometry, albedoLevels, submitPbr(sprite, geometry), null, null, FIRST_FRAME));
		} catch (RuntimeException exception) {
			freeSlot(geometry);
			failedSprites++;
			AtlasStream.LOGGER.warn("Could not prepare near sprite {}: {}", sprite.contents().name(), exception.getMessage());
		}
	}

	private void finishJob(Job job) {
		if (job.previous != null) {
			finishRescale(job);
			return;
		}
		try {
			List<List<LevelData>> pbr = job.pbr.get();
			long[] pageKeys = pageKeys(job.albedo);
			write(albedo, job.albedo);
			write(normal, pbr.get(0));
			write(specular, pbr.get(1));
			if (compact) {
				writeRemap(job.geometry, true);
			}
			pagesBySprite.put(job.sprite, pageKeys);
			for (long key : pagesBySprite.get(job.sprite)) {
				pageRefs.merge(key, 1, Integer::sum);
			}
			lastNeeded.put(job.sprite, System.nanoTime());
			residentSprites++;
			resident.put(job.sprite, job.geometry);
			RESIDENCY_REVISION.incrementAndGet();
		} catch (java.util.concurrent.ExecutionException | InterruptedException | RuntimeException exception) {
			freeSlot(job.geometry);
			failedSprites++;
			AtlasStream.LOGGER.error("Could not upload near sprite {}", job.sprite.contents().name(), exception);
			if (exception instanceof IllegalStateException) {
				failed = true;
			}
		}
	}

	// Swaps a resident sprite's slot contents for a rescaled copy. Shrinking happens in the corner of the same slot.
	private void finishRescale(Job job) {
		TextureAtlasSprite sprite = job.sprite;
		Geometry old = job.previous;
		Geometry target = job.geometry;
		boolean shrink = target.x == old.x && target.y == old.y;
		rescaling.remove(sprite);
		if (resident.get(sprite) != old) {
			if (!shrink) {
				freeSlot(target);
			}
			return;
		}
		int previousBinding = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		try {
			List<List<LevelData>> pbr = job.pbr.get();
			FrameKey displayedFrame = lastFrame.getOrDefault(sprite, FIRST_FRAME);
			List<LevelData> albedo = sprite.contents().isAnimated() && !displayedFrame.equals(job.frame)
				? animationLevels(sprite, target, displayedFrame) : job.albedo;
			long[] newPages = pageKeys(albedo);
			write(this.albedo, albedo);
			write(normal, pbr.get(0));
			write(specular, pbr.get(1));
			writeRemap(target, true);
			for (long key : newPages) {
				pageRefs.merge(key, 1, Integer::sum);
			}
			Set<Long> released = new java.util.HashSet<>();
			for (long key : SparsePageRuns.releaseReferences(pageRefs, pagesBySprite.get(sprite))) {
				released.add(key);
			}
			pagesBySprite.put(sprite, newPages);
			resident.put(sprite, target);
			if (sprite.contents().isAnimated()) {
				lastFrame.put(sprite, displayedFrame);
			}
			if (shrink) {
				if (old.slotW > target.slotW) {
					freeSlots.release(old.x + target.slotW, old.y, old.slotW - target.slotW, target.slotH);
				}
				if (old.slotH > target.slotH) {
					freeSlots.release(old.x, old.y + target.slotH, old.slotW, old.slotH - target.slotH);
				}
			} else {
				freeSlot(old);
			}
			if (target.shift > old.shift) {
				rescaledDown++;
			} else {
				rescaledUp++;
			}
			uncommitReleased(released);
			checkGl("rescaling a near sprite");
			if (job.growthVictim != null) {
				growsAfterEviction++;
				lastGrowAfterEviction = sprite.contents().name() + " displaced " + job.growthVictim;
				growthVictims.put(sprite, job.growthVictim);
			}
			RESIDENCY_REVISION.incrementAndGet();
		} catch (java.util.concurrent.ExecutionException | InterruptedException | RuntimeException exception) {
			AtlasStream.LOGGER.error("Could not rescale near sprite {}", sprite.contents().name(), exception);
			if (!shrink) {
				freeSlot(target);
			}
			if (exception instanceof IllegalStateException) {
				failed = true;
			}
		} finally {
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousBinding);
		}
	}

	private Geometry geometry(TextureAtlasSprite sprite, int shift) {
		int w = sprite.contents().width();
		int h = sprite.contents().height();
		int padX = Math.round(sprite.getU0() * bigWidth) - sprite.getX();
		int padY = Math.round(sprite.getV0() * bigHeight) - sprite.getY();
		if (w <= 0 || h <= 0 || padX < 0 || padY < 0
				|| sprite.getX() < 0 || sprite.getY() < 0
				|| sprite.getX() + w + padX * 2 > bigWidth || sprite.getY() + h + padY * 2 > bigHeight) {
			return null;
		}
		if (!compact) {
			return new Geometry(sprite.getX(), sprite.getY(), w, h, padX, padY, sprite.getX(), sprite.getY(), 0, 0, 0);
		}
		if (sprite.getX() % cell != 0 || sprite.getY() % cell != 0) {
			if (!misalignedLogged) {
				misalignedLogged = true;
				AtlasStream.LOGGER.warn("Sprite {} is not aligned to {} texels; the compact near atlas cannot hold it",
					sprite.contents().name(), cell);
			}
			return null;
		}
		int[] size = slotSize(w, h, padX, padY, shift);
		int slotW = size[0];
		int slotH = size[1];
		int[] slot = allocateSlot(slotW, slotH);
		if (slot == null) {
			slotsFull = true;
			return null;
		}
		return new Geometry(slot[0], slot[1], w, h, padX, padY, sprite.getX(), sprite.getY(), slotW, slotH, shift);
	}

	private List<LevelData> albedoLevels(TextureAtlasSprite sprite, Geometry geometry, int frameIndex) {
		SpriteContentsAccessor contents = (SpriteContentsAccessor) sprite.contents();
		NativeImage[] mips = contents.atlasStream$getMipImages();
		var transparency = sprite.contents().transparency();
		boolean preserveTransparent = PRESERVE_TRANSPARENT_MIPS
			&& contents.atlasStream$getMipmapStrategy() == MipmapStrategy.AUTO
			&& transparency.hasTransparent() && transparency.hasTranslucent();
		TranslucentMipAlpha correctedAlpha = null;
		int columns = Math.max(1, mips[0].getWidth() / Math.max(1, geometry.width));
		int rows = Math.max(1, mips[0].getHeight() / Math.max(1, geometry.height));
		int frameColumn = frameIndex % columns;
		int frameRow = Math.min(rows - 1, frameIndex / columns);
		List<LevelData> levels = new ArrayList<>();
		int shift = geometry.shift;
		// A shifted slot starts at the sprite's level `shift`; levels past the stored chain are box-filtered.
		int limit = shift == 0 ? Math.min(mipLevels, mips.length) : shift + mipLevels;
		int[] source = null;
		int sw = 0;
		int sh = 0;
		for (int level = 0; level < limit; level++) {
			if (level < mips.length) {
				NativeImage image = mips[level];
				sw = Math.max(1, image.getWidth() / columns);
				sh = Math.max(1, image.getHeight() / rows);
				int originX = frameColumn * sw;
				int originY = frameRow * sh;
				source = new int[sw * sh];
				for (int y = 0; y < sh; y++) {
					for (int x = 0; x < sw; x++) {
						source[y * sw + x] = image.getPixel(originX + x, originY + y);
					}
				}
				if (preserveTransparent) {
					if (level == 0) {
						correctedAlpha = new TranslucentMipAlpha(source, sw, sh);
					} else {
						correctedAlpha.applyNext(source, sw, sh);
					}
				}
			} else {
				source = halve(source, sw, sh);
				sw = Math.max(1, sw / 2);
				sh = Math.max(1, sh / 2);
			}
			if (level >= shift) {
				levels.add(padded(level - shift, geometry, source, sw, sh));
			}
		}
		return levels;
	}

	private static int[] halve(int[] source, int sw, int sh) {
		int nw = Math.max(1, sw / 2);
		int nh = Math.max(1, sh / 2);
		int[] out = new int[nw * nh];
		for (int y = 0; y < nh; y++) {
			int y0 = Math.min(sh - 1, y * 2);
			int y1 = Math.min(sh - 1, y * 2 + 1);
			for (int x = 0; x < nw; x++) {
				int x0 = Math.min(sw - 1, x * 2);
				int x1 = Math.min(sw - 1, x * 2 + 1);
				int a = source[y0 * sw + x0];
				int b = source[y0 * sw + x1];
				int c = source[y1 * sw + x0];
				int d = source[y1 * sw + x1];
				int result = 0;
				for (int shiftBits = 0; shiftBits < 32; shiftBits += 8) {
					int sum = ((a >>> shiftBits) & 0xFF) + ((b >>> shiftBits) & 0xFF)
						+ ((c >>> shiftBits) & 0xFF) + ((d >>> shiftBits) & 0xFF);
					result |= ((sum + 2) >> 2) << shiftBits;
				}
				out[y * nw + x] = result;
			}
		}
		return out;
	}

	private List<LevelData> pbrLevels(
		Identifier name,
		String suffix,
		int defaultPixel,
		PixelAverager averager,
		Geometry geometry
	) throws IOException {
		int w = geometry.width;
		int h = geometry.height;
		int[] current = new int[w * h];
		Arrays.fill(current, defaultPixel);
		Optional<Resource> resource = resourceManager.getResource(Identifier.fromNamespaceAndPath(
			name.getNamespace(),
			"textures/" + name.getPath() + suffix + ".png"
		));
		if (resource.isPresent()) {
			try (InputStream input = resource.get().open(); NativeImage source = NativeImage.read(input)) {
				int sourceWidth = source.getWidth();
				// Animated sprites store frames in a strip; only the first frame is used.
				int frameHeight = Math.min(source.getHeight(), Math.max(1, (int) ((long) sourceWidth * h / w)));
				for (int y = 0; y < h; y++) {
					for (int x = 0; x < w; x++) {
						current[y * w + x] = source.getPixel(x * sourceWidth / w, y * frameHeight / h);
					}
				}
			}
		}
		List<LevelData> levels = new ArrayList<>();
		int currentWidth = w;
		int currentHeight = h;
		for (int level = 0; level < mipLevels + geometry.shift; level++) {
			if (level > 0) {
				int nextWidth = Math.max(1, currentWidth / 2);
				int nextHeight = Math.max(1, currentHeight / 2);
				int[] next = new int[nextWidth * nextHeight];
				for (int y = 0; y < nextHeight; y++) {
					int y0 = Math.min(currentHeight - 1, y * 2);
					int y1 = Math.min(currentHeight - 1, y * 2 + 1);
					for (int x = 0; x < nextWidth; x++) {
						int x0 = Math.min(currentWidth - 1, x * 2);
						int x1 = Math.min(currentWidth - 1, x * 2 + 1);
						next[y * nextWidth + x] = averager.average(
							current[y0 * currentWidth + x0],
							current[y0 * currentWidth + x1],
							current[y1 * currentWidth + x0],
							current[y1 * currentWidth + x1]
						);
					}
				}
				current = next;
				currentWidth = nextWidth;
				currentHeight = nextHeight;
			}
			if (level >= geometry.shift) {
				levels.add(padded(level - geometry.shift, geometry, current, currentWidth, currentHeight));
			}
		}
		return levels;
	}

	// Extends the sprite's edge pixels into its atlas padding, as vanilla's clamped sprite blit does.
	private static LevelData padded(int level, Geometry geometry, int[] source, int sw, int sh) {
		int qw = Math.max(sw, Math.max(1, (geometry.width + 2 * geometry.padX) >> (level + geometry.shift)));
		int qh = Math.max(sh, Math.max(1, (geometry.height + 2 * geometry.padY) >> (level + geometry.shift)));
		int padX = (qw - sw) / 2;
		int padY = (qh - sh) / 2;
		int[] out = new int[qw * qh];
		for (int y = 0; y < qh; y++) {
			int sy = Math.clamp(y - padY, 0, sh - 1);
			for (int x = 0; x < qw; x++) {
				int pixel = source[sy * sw + Math.clamp(x - padX, 0, sw - 1)];
				// ARGB to little-endian RGBA bytes, ready for a direct upload.
				out[y * qw + x] = (pixel & 0xFF00FF00) | ((pixel >> 16) & 0xFF) | ((pixel & 0xFF) << 16);
			}
		}
		return new LevelData(level, geometry.x >> level, geometry.y >> level, qw, qh, out);
	}

	private void write(Layer layer, List<LevelData> levels) {
		writeAll(layer, List.of(levels));
	}

	private void writeAll(Layer layer, List<List<LevelData>> batch) {
		int previousBinding = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
		int alignment = GL11.glGetInteger(GL11.GL_UNPACK_ALIGNMENT);
		int rowLength = GL11.glGetInteger(GL11.GL_UNPACK_ROW_LENGTH);
		int skipPixels = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_PIXELS);
		int skipRows = GL11.glGetInteger(GL11.GL_UNPACK_SKIP_ROWS);
		clearGlErrors();
		GL11.glBindTexture(GL11.GL_TEXTURE_2D, layer.id);
		try {
			GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, 4);
			GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, 0);
			GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, 0);
			GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, 0);
			for (List<LevelData> levels : batch) {
				for (LevelData data : levels) {
					commit(layer, data);
					ByteBuffer buffer = MemoryUtil.memAlloc(data.width * data.height * 4);
					try {
						IntBuffer ints = buffer.asIntBuffer();
						ints.put(data.argb);
						GL11.glTexSubImage2D(
							GL11.GL_TEXTURE_2D, data.level, data.x, data.y, data.width, data.height,
							GL11.GL_RGBA, GL11.GL_UNSIGNED_BYTE, buffer
						);
					} finally {
						MemoryUtil.memFree(buffer);
					}
				}
			}
			checkGl("uploading a near sprite");
		} finally {
			GL11.glPixelStorei(GL11.GL_UNPACK_ALIGNMENT, alignment);
			GL11.glPixelStorei(GL11.GL_UNPACK_ROW_LENGTH, rowLength);
			GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_PIXELS, skipPixels);
			GL11.glPixelStorei(GL11.GL_UNPACK_SKIP_ROWS, skipRows);
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousBinding);
		}
	}

	private void commit(Layer layer, LevelData data) {
		int levelWidth = Math.max(1, width >> data.level);
		int levelHeight = Math.max(1, height >> data.level);
		int lastPageX = Math.min(levelWidth - 1, data.x + data.width - 1) / PAGE;
		int lastPageY = Math.min(levelHeight - 1, data.y + data.height - 1) / PAGE;
		for (int pageY = data.y / PAGE; pageY <= lastPageY; pageY++) {
			for (int pageX = data.x / PAGE; pageX <= lastPageX; pageX++) {
				long key = ((long) data.level << 48) | ((long) pageX << 24) | pageY;
				if (!layer.committedPages.add(key)) {
					continue;
				}
				int commitWidth = Math.min(PAGE, levelWidth - pageX * PAGE);
				int commitHeight = Math.min(PAGE, levelHeight - pageY * PAGE);
				ARBSparseTexture.glTexPageCommitmentARB(
					GL11.GL_TEXTURE_2D, data.level, pageX * PAGE, pageY * PAGE, 0, commitWidth, commitHeight, 1, true
				);
				layer.committedBytes += (long) commitWidth * commitHeight * 4;
			}
		}
		checkGl("committing sparse pages");
	}

	private static void clearGlErrors() {
		for (int i = 0; i < 8 && GL11.glGetError() != GL11.GL_NO_ERROR; i++) {
			// Drain stale errors so they are not blamed on this upload.
		}
	}

	private static void checkGl(String action) {
		int error = GL11.glGetError();
		if (error != GL11.GL_NO_ERROR) {
			throw new IllegalStateException("OpenGL error " + error + " while " + action);
		}
	}

	@Override
	public void close() {
		if (closed) {
			return;
		}
		closed = true;
		if (albedoBaseMipView != null) {
			albedoBaseMipView.close();
			albedoBaseMipView = null;
		}
		RESIDENCY_REVISION.incrementAndGet();
		executor.shutdownNow();
		jobs.clear();
		incoming.clear();
		compactPending.clear();
		retryIncoming.clear();
		IrisPbrAtlasReducer.unregisterHolder(albedo.id);
		for (AbstractTexture wrapper : List.of(normalWrapper, specularWrapper)) {
			((AbstractTextureAccessor) wrapper).atlasStream$setTexture(null);
			((AbstractTextureAccessor) wrapper).atlasStream$setTextureView(null);
		}
		closeQuietly(albedo);
		closeQuietly(normal);
		closeQuietly(specular);
		try {
			closeRemap();
		} catch (RuntimeException exception) {
			AtlasStream.LOGGER.warn("Could not release the near remap texture", exception);
		}
	}

	private static void closeQuietly(Layer layer) {
		if (layer != null) {
			try {
				layer.view.close();
				layer.texture.close();
			} catch (RuntimeException exception) {
				AtlasStream.LOGGER.warn("Could not release a sparse near atlas", exception);
			}
		}
	}

	private static final class Layer {
		final int id;
		final GpuTexture texture;
		final GpuTextureView view;
		final Set<Long> committedPages = new java.util.HashSet<>();
		long committedBytes;

		private Layer(int id, GpuTexture texture, GpuTextureView view) {
			this.id = id;
			this.texture = texture;
			this.view = view;
		}

		static Layer create(String label, int width, int height, int mipLevels) {
			int previousBinding = GL11.glGetInteger(GL11.GL_TEXTURE_BINDING_2D);
			clearGlErrors();
			int id = GL11.glGenTextures();
			try {
				GL11.glBindTexture(GL11.GL_TEXTURE_2D, id);
				GL11.glTexParameteri(GL11.GL_TEXTURE_2D, ARBSparseTexture.GL_TEXTURE_SPARSE_ARB, GL11.GL_TRUE);
				GL11.glTexParameteri(GL11.GL_TEXTURE_2D, ARBSparseTexture.GL_VIRTUAL_PAGE_SIZE_INDEX_ARB, 0);
				GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LEVEL, mipLevels - 1);
				GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MIN_LOD, 0);
				GL11.glTexParameteri(GL11.GL_TEXTURE_2D, GL12.GL_TEXTURE_MAX_LOD, mipLevels - 1);
				GL42.glTexStorage2D(GL11.GL_TEXTURE_2D, mipLevels, GL11.GL_RGBA8, width, height);
				checkGl("allocating " + label);
			} catch (RuntimeException | Error exception) {
				GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousBinding);
				GL11.glDeleteTextures(id);
				throw exception;
			}
			GL11.glBindTexture(GL11.GL_TEXTURE_2D, previousBinding);
			GpuTexture texture = new SparseGlTexture(label, width, height, mipLevels, id, true);
			GpuTextureView view;
			try {
				view = RenderSystem.getDevice().createTextureView(texture);
			} catch (RuntimeException | Error exception) {
				texture.close();
				throw exception;
			}
			return new Layer(id, texture, view);
		}
	}

	private static final class Wrapper extends AbstractTexture {
	}

	private record PreparedFrame(FrameKey key, Geometry geometry, Future<List<LevelData>> levels) {
	}

	private record FrameKey(int frame, int nextFrame, float weight) {
	}

	private record Geometry(
		int x, int y, int width, int height, int padX, int padY, int bigX, int bigY, int slotW, int slotH, int shift
	) {
	}

	private record LevelData(int level, int x, int y, int width, int height, int[] argb) {
	}

	// previous is the sprite's current geometry for a rescale and null for a new sprite.
	private record Job(
		TextureAtlasSprite sprite, Geometry geometry, List<LevelData> albedo,
		Future<List<List<LevelData>>> pbr, Geometry previous, String growthVictim, FrameKey frame
	) {
	}
}
