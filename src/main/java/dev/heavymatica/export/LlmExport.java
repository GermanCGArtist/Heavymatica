package dev.heavymatica.export;

import dev.heavymatica.HeavymaticaMod;
import dev.heavymatica.place.HeavymaticPlacement;
import net.fabricmc.fabric.api.client.event.lifecycle.v1.ClientTickEvents;
import net.fabricmc.fabric.api.client.networking.v1.ClientPlayConnectionEvents;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.file.Path;
import java.util.List;

/**
 * "Export for Manhattan / LLM": queues a multi-threaded terrain scan, then streams the text to
 * config/heavymatica/exports/ and copies it to the clipboard when within size limits. Client thread only.
 */
public final class LlmExport {
    private LlmExport() {}

    /** Enqueues the export; progress and the result are reported in chat. */
    public static void start(HeavymaticPlacement placement) {
        ExportQueue.enqueue(placement.presetName(), () -> {
            ExportQueue.chat("Scanning " + placement.presetName() + "...");
            TerrainScanner.start(placement, scans -> {
                try {
                    finish(placement, scans);
                } finally {
                    ExportQueue.finishCurrent();
                }
            });
        });
    }

    /** 0..1 while an export of this placement is scanning, -1 otherwise (for a progress label on the button). */
    public static float progress(HeavymaticPlacement placement) {
        return TerrainScanner.progress(placement);
    }

    /** Registers the tick and disconnect handlers. Called once at start. */
    public static void init() {
        ClientTickEvents.END_CLIENT_TICK.register(client -> {
            TerrainScanner.tick();
            FolderExport.tick();
        });
        ClientPlayConnectionEvents.DISCONNECT.register((handler, client) -> {
            TerrainScanner.cancelAll();
            FolderExport.cancel();
            ExportQueue.clear();
        });
    }

    private static void finish(HeavymaticPlacement p, List<RegionScan> scans) {
        Path file = FabricLoader.getInstance().getConfigDir().resolve("heavymatica").resolve("exports")
                .resolve(LlmExportText.sanitize(p.presetName()) + ".txt");
        try (ExportQueue.StreamingSink sink = new ExportQueue.StreamingSink(file)) {
            LlmExportText.writeTo(p, scans, sink);
            long lines = sink.lineCount();
            if (sink.copiedToClipboard()) {
                Minecraft.getInstance().keyboardHandler.setClipboard(sink.clipboardText());
                ExportQueue.chat("Copied " + p.presetName() + " for Manhattan / LLM (" + lines + " lines), also saved to " + file);
            } else {
                ExportQueue.chat("Saved " + p.presetName() + " for Manhattan / LLM (" + lines + " lines) to " + file + " (too large for clipboard)");
            }
        } catch (IOException e) {
            HeavymaticaMod.LOGGER.warn("could not save export", e);
            ExportQueue.chat("Exporting " + p.presetName() + " failed: " + e.getMessage());
        }
    }
}
