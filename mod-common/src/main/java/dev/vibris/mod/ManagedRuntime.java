package dev.vibris.mod;

import dev.vibris.core.VibrisBootstrap;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.channels.FileChannel;
import java.nio.channels.FileLock;
import java.nio.file.Files;
import java.nio.file.LinkOption;
import java.nio.file.Path;
import java.nio.file.StandardOpenOption;
import java.nio.file.attribute.FileTime;
import java.time.Duration;
import java.util.UUID;

/** Only the private-desktop launcher lends the client this instance identity. */
final class ManagedRuntime {
	private static final long IDLE_NANOS = Duration.ofMinutes(5).toNanos();
	private static final long CHECK_NANOS = Duration.ofSeconds(1).toNanos();
	private final Path activityFile;
	private final Path restartFile;
	private final UUID instance;
	private long lastCheck = System.nanoTime() - CHECK_NANOS;
	private final IdleDeadline deadline = new IdleDeadline();
	// Retain the exclusive lock until this process exits, even while the listener shuts down.
	private FileLock exiting;
	private boolean reportedFailure;

	private ManagedRuntime(Path game, UUID instance) {
		var config = game.resolve("config/vibris");
		activityFile = config.resolve("mcp-activity.lock");
		restartFile = config.resolve("mcp-restart-" + instance);
		this.instance = instance;
	}

	static ManagedRuntime detect(Path game) {
		var marker = System.getenv("VIBRIS_MANAGED_INSTANCE");
		var directory = System.getenv("VIBRIS_MANAGED_GAME_DIRECTORY");
		if (marker == null || directory == null || !System.getProperty("os.name", "").startsWith("Windows")) return null;
		try {
			var instance = UUID.fromString(marker);
			if (Files.isSameFile(game, Path.of(directory))) {
				VibrisClient.LOGGER.info("Vibris private runtime {} owns lifecycle for PID {}", instance,
					ProcessHandle.current().pid());
				return new ManagedRuntime(game, instance);
			}
		} catch (IOException | IllegalArgumentException exception) {
			VibrisClient.LOGGER.warn("Vibris could not verify the managed runtime identity", exception);
		}
		return null;
	}

	void tick(VibrisBootstrap bootstrap, Minecraft minecraft, long now) {
		if (exiting != null || now - lastCheck < CHECK_NANOS) return;
		lastCheck = now;
		if (bootstrap.managedIdleGeneration() == null) {
			deadline.busy();
			return;
		}
		try {
			var channel = FileChannel.open(activityFile, StandardOpenOption.WRITE, StandardOpenOption.CREATE,
				LinkOption.NOFOLLOW_LINKS);
			try {
				var lock = channel.tryLock(0, 1, false);
				Long generation = bootstrap.managedIdleGeneration();
				if (lock == null || generation == null) {
					deadline.busy();
					return;
				}
				var work = Files.getLastModifiedTime(activityFile, LinkOption.NOFOLLOW_LINKS);
				if (deadline.elapsed(now, generation, work) && bootstrap.beginManagedExit(generation)) {
					exiting = lock;
					VibrisClient.LOGGER.info("Vibris private runtime {} is saving and exiting after 300 seconds idle", instance);
					minecraft.stop();
				}
			} finally {
				if (exiting == null) channel.close();
			}
			reportedFailure = false;
		} catch (IOException exception) {
			deadline.busy();
			if (!reportedFailure) VibrisClient.LOGGER.warn("Vibris cannot verify all MCP work is idle", exception);
			reportedFailure = true;
		}
	}

	static final class IdleDeadline {
		private long since;
		private FileTime work;
		private long generation;

		void busy() { work = null; }

		boolean elapsed(long now, long coreGeneration, FileTime bridgeActivity) {
			if (!bridgeActivity.equals(work) || coreGeneration != generation) {
				since = now;
				work = bridgeActivity;
				generation = coreGeneration;
			}
			return now - since >= IDLE_NANOS;
		}
	}

	void requestRestart() {
		try {
			Files.createFile(restartFile);
		} catch (IOException exception) {
			throw new IllegalStateException("Cannot notify the private desktop launcher of the planned restart", exception);
		}
	}
}
