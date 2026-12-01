package dev.vibris.mod;

import java.nio.file.attribute.FileTime;
import java.util.concurrent.TimeUnit;
import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ManagedRuntimeTest {
	private static long ns(long seconds) { return TimeUnit.SECONDS.toNanos(seconds); }

	@Test
	void busyWorkAndShortBridgeWritesBothRequireAFreshFullIdleWindow() {
		var deadline = new ManagedRuntime.IdleDeadline();
		var initial = FileTime.fromMillis(100);
		assertFalse(deadline.elapsed(ns(1), 0, initial));
		assertFalse(deadline.elapsed(ns(299), 0, initial));
		deadline.busy();
		assertFalse(deadline.elapsed(ns(630), 1, initial));
		assertFalse(deadline.elapsed(ns(929), 1, initial));
		var finishedWriteback = FileTime.fromMillis(101);
		assertFalse(deadline.elapsed(ns(930), 1, finishedWriteback));
		assertFalse(deadline.elapsed(ns(1229), 1, finishedWriteback));
		assertTrue(deadline.elapsed(ns(1230), 1, finishedWriteback));
		assertFalse(deadline.elapsed(ns(1230), 2, finishedWriteback));
	}
}
