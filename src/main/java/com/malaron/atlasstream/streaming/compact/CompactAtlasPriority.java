package com.malaron.atlasstream.streaming.compact;

import com.malaron.atlasstream.lod.SectionLodPolicy;

public final class CompactAtlasPriority {
	private static final double IMMEDIATE_SECTION_REACH = 4.0;
	private CompactAtlasPriority() {
	}

	public static boolean isImmediateSection(
		int sectionX, int sectionY, int sectionZ, double cameraX, double cameraY, double cameraZ
	) {
		return SectionLodPolicy.distanceToSection(sectionX, sectionY, sectionZ, cameraX, cameraY, cameraZ)
			<= IMMEDIATE_SECTION_REACH;
	}

	// Lower values are more important.
	public static int compare(boolean firstPreferred, double firstDistance, boolean secondPreferred, double secondDistance) {
		int tier = Boolean.compare(secondPreferred, firstPreferred);
		return tier != 0 ? tier : Double.compare(firstDistance, secondDistance);
	}

	public static boolean canEvict(
		boolean waitingPreferred, double waitingDistance,
		boolean residentPreferred, double residentDistance, double margin
	) {
		if (waitingPreferred != residentPreferred) {
			return waitingPreferred;
		}
		return residentDistance > waitingDistance + margin;
	}

	// Touched sprites tie on distance, so one that is no longer being drawn can yield to one that is.
	public static boolean canEvictStaleTouched(long waitingTouchedNanos, long residentTouchedNanos, long staleNanos) {
		return waitingTouchedNanos - residentTouchedNanos >= staleNanos;
	}

	public static boolean canEvictForGrowth(boolean growingPreferred, boolean residentPreferred) {
		return growingPreferred && !residentPreferred;
	}

	public static int compareVisibility(boolean firstVisible, boolean secondVisible) {
		return Boolean.compare(secondVisible, firstVisible);
	}

	public static boolean canDisplaceOffscreen(boolean incomingVisible, boolean residentVisible, boolean residentKnown) {
		return incomingVisible && !residentVisible && residentKnown;
	}

	public static boolean sectionMayBeVisible(
		double dx, double dy, double dz, double forwardX, double forwardY, double forwardZ,
		double drawReach, double halfAngle, double sectionRadius
	) {
		double distance = Math.sqrt(dx * dx + dy * dy + dz * dz);
		if (distance - sectionRadius > drawReach) {
			return false;
		}
		if (distance <= sectionRadius) {
			return true;
		}
		double cosine = (dx * forwardX + dy * forwardY + dz * forwardZ) / distance;
		double angle = Math.acos(Math.max(-1.0, Math.min(1.0, cosine)));
		return angle <= halfAngle + Math.asin(Math.min(1.0, sectionRadius / distance));
	}
}
