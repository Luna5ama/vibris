package dev.vibris.mod;

import dev.vibris.api.HudMode;

import java.util.Objects;
import java.util.function.BooleanSupplier;
import java.util.function.Consumer;

/** Presentation owned by the client thread for the duration of one job. */
final class JobHud implements AutoCloseable {
	private final BooleanSupplier readHideGui;
	private final Consumer<Boolean> writeHideGui;
	private boolean previousHideGui;
	private HudMode mode;

	JobHud(BooleanSupplier readHideGui, Consumer<Boolean> writeHideGui) {
		this.readHideGui = readHideGui;
		this.writeHideGui = writeHideGui;
	}

	void begin(HudMode mode) {
		if (this.mode != null) throw new IllegalStateException("A job already owns HUD presentation");
		previousHideGui = readHideGui.getAsBoolean();
		this.mode = Objects.requireNonNull(mode);
		writeHideGui.accept(mode == HudMode.F1);
	}

	void beforeReload(HudMode reloadMode) {
		if (mode == HudMode.HUD_ONLY) {
			writeHideGui.accept(false);
		} else if (mode == HudMode.F1 || reloadMode == HudMode.F1) {
			writeHideGui.accept(true);
			// Legacy shader reload leaves F1 enabled, including on reload failure.
			if (mode == HudMode.F1) previousHideGui = true;
		}
	}

	boolean suppressHud() {
		return mode == HudMode.HUD_ONLY;
	}

	@Override
	public void close() {
		if (mode == null) return;
		mode = null;
		writeHideGui.accept(previousHideGui);
	}
}
