package com.malaron.atlasstream.client.atlas;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class NearAtlasAnimationGeometryTest {
	@Test
	void rejectsAFramePreparedBeforeRescaleOrEvictionEvenIfSlotCoordinatesMatch() {
		record Slot(int x, int y) {}
		Slot original = new Slot(16, 32);

		assertTrue(NearAtlas.isCurrentAnimationGeometry(original, original));
		assertFalse(NearAtlas.isCurrentAnimationGeometry(original, new Slot(16, 32)));
		assertFalse(NearAtlas.isCurrentAnimationGeometry(original, null));
	}
}
