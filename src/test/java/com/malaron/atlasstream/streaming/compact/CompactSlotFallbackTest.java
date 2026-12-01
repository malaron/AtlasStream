package com.malaron.atlasstream.streaming.compact;

import static org.junit.jupiter.api.Assertions.assertEquals;

import org.junit.jupiter.api.Test;

class CompactSlotFallbackTest {
	@Test
	void reservesLargestAvailableSizeBeforeTryingSmallerSlots() {
		CompactFreeSlots slots = new CompactFreeSlots();
		slots.releaseSlot(0, 0, 1088, 1088);
		slots.release(1100, 0, 288, 288);

		assertEquals(0, reserve(slots, 0, 2));
		assertEquals(2, reserve(slots, 0, 2));
		assertEquals(-1, reserve(slots, 0, 2));
	}

	@Test
	void respectsScalingLimitAndSimulatesReservationsWithoutConsumingRealSlots() {
		CompactFreeSlots slots = new CompactFreeSlots();
		slots.release(0, 0, 288, 288);
		CompactFreeSlots simulated = slots.copy();

		assertEquals(-1, reserve(simulated, 0, 1));
		assertEquals(2, reserve(simulated, 0, 2));
		assertEquals(-1, reserve(simulated, 0, 2));
		assertEquals(2, reserve(slots, 0, 2));
	}

	private static int reserve(CompactFreeSlots slots, int initial, int max) {
		int[] sizes = {1088, 544, 288};
		return CompactSlotFallback.allocate(initial, max,
			shift -> slots.allocate(sizes[shift], sizes[shift]) != null);
	}
}
