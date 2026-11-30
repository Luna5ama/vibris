package dev.vibris.mod;

import dev.vibris.api.HudMode;
import org.junit.jupiter.api.Test;

import java.util.concurrent.atomic.AtomicBoolean;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

class JobHudTest {
	@Test
	void sequentialJobsKeepF1AndHudOnlyIndependent() {
		var hideGui = new AtomicBoolean();
		var hud = new JobHud(hideGui::get, hideGui::set);
		hud.begin(HudMode.F1);
		assertTrue(hideGui.get());
		assertFalse(hud.suppressHud());
		hud.close();
		assertFalse(hideGui.get());

		hideGui.set(true);
		hud.begin(HudMode.HUD_ONLY);
		assertFalse(hideGui.get());
		assertTrue(hud.suppressHud());
		hideGui.set(true);
		hud.beforeReload(HudMode.F1);
		assertFalse(hideGui.get());
		hud.close();
		hud.close();
		assertTrue(hideGui.get());
		assertFalse(hud.suppressHud());

		hud.begin(HudMode.F1);
		assertTrue(hideGui.get());
		assertFalse(hud.suppressHud());
		hud.close();
	}

	@Test
	void legacyReloadRetainsF1AndHudOnlyRestorationKeepsTheIdleOption() {
		var hideGui = new AtomicBoolean();
		var hud = new JobHud(hideGui::get, hideGui::set);
		hud.begin(HudMode.F1);
		hud.beforeReload(HudMode.F1);
		hud.close();
		assertTrue(hideGui.get());

		hideGui.set(false);
		hud.begin(HudMode.HUD_ONLY);
		hud.beforeReload(HudMode.F1);
		hud.close();
		hud.beforeReload(HudMode.HUD_ONLY);
		assertFalse(hideGui.get());
		assertFalse(hud.suppressHud());
		hud.beforeReload(HudMode.F1);
		assertTrue(hideGui.get());
	}

	@Test
	void failedSequenceReleasesPresentationAndRestoresTheUserOption() {
		var hideGui = new AtomicBoolean(true);
		var hud = new JobHud(hideGui::get, hideGui::set);
		assertThrows(IllegalStateException.class, () -> {
			try (hud) {
				hud.begin(HudMode.HUD_ONLY);
				hud.begin(HudMode.F1);
			}
		});
		assertTrue(hideGui.get());
		assertFalse(hud.suppressHud());
	}
}
