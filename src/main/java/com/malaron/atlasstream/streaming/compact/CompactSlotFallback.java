package com.malaron.atlasstream.streaming.compact;

import java.util.function.IntPredicate;

public final class CompactSlotFallback {
	private CompactSlotFallback() {
	}

	public static int allocate(int initialShift, int maxShift, IntPredicate tryShift) {
		for (int shift = initialShift; shift <= maxShift; shift++) {
			if (tryShift.test(shift)) {
				return shift;
			}
		}
		return -1;
	}
}
