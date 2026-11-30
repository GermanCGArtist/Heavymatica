package dev.heavymatica.export;

import dev.heavymatica.HeavymaticaMod;
import dev.heavymatica.core.HeavymaticRegion;
import dev.heavymatica.place.HeavymaticPlacement;
import dev.heavymatica.place.PlacementStore;
import dev.vitruvius.api.FolderActionContext;
import net.fabricmc.loader.api.FabricLoader;
import net.minecraft.client.Minecraft;

import java.io.IOException;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * "Export" on a folder row or group selection: queues a job that scans the heavymatics with {@link TerrainScanner}
 * and streams one combined text directly to disk (and to clipboard if within size limits). Client thread only.
 */
public final class FolderExport {
    private static Job running;

    private FolderExport() {}

    /** The folder action handler. */
    public static void run(FolderActionContext ctx) {
        Set<String> ids = new HashSet<>(ctx.entryIds());
        List<HeavymaticPlacement> placements = new ArrayList<>();
        for (HeavymaticPlacement p : PlacementStore.all()) if (ids.contains(p.entryId())) placements.add(p);
        if (placements.isEmpty()) {
            ExportQueue.chat("No heavymatics in folder " + ctx.folderName() + ".");
            return;
        }
        List<String> order = ctx.entryIds();   // keep the folder's list order
        placements.sort(Comparator.comparingInt(p -> order.indexOf(p.entryId())));
        ExportQueue.enqueue("folder " + ctx.folderName(), () -> startJob(ctx.folderName(), placements, true));
    }

    /**
     * Queues scanning of a given list of placements (they need not be in the store: array copies are stand-alone
     * snapshots) and writes one combined text named {@code name}.
     */
    public static void runGroup(String name, List<HeavymaticPlacement> placements) {
        if (placements.isEmpty()) {
            ExportQueue.chat("No heavymatics to export.");
            return;
        }
        List<HeavymaticPlacement> copy = new ArrayList<>(placements);
        ExportQueue.enqueue(name, () -> startJob(name, copy, false));
    }

    private static void startJob(String name, List<HeavymaticPlacement> placements, boolean isFolder) {
        Path file = FabricLoader.getInstance().getConfigDir().resolve("heavymatica").resolve("exports")
                .resolve(LlmExportText.sanitize(name) + ".txt");
        ExportQueue.StreamingSink sink;
        try {
            sink = new ExportQueue.StreamingSink(file);
            writeHeader(name, placements, sink);
        } catch (IOException e) {
            HeavymaticaMod.LOGGER.warn("could not open folder export file", e);
            ExportQueue.chat("Exporting " + name + " failed: " + e.getMessage());
            ExportQueue.finishCurrent();
            return;
        }
        ExportQueue.chat((isFolder ? "Scanning folder " : "Scanning ") + name + " (" + placements.size() + " heavymatics)...");
        running = new Job(name, placements, file, sink);
        running.startNext();
    }

    private static void writeHeader(String folderName, List<HeavymaticPlacement> placements, Appendable out) throws IOException {
        out.append("// Folder ").append(folderName).append(": ").append(Integer.toString(placements.size()))
                .append(placements.size() == 1 ? " heavymatic" : " heavymatics").append('\n');
        Map<String, List<String>> owners = new LinkedHashMap<>();
        for (HeavymaticPlacement p : placements) {
            for (HeavymaticRegion r : p.spec().regions()) {
                owners.computeIfAbsent(p.manhattanAreaName(r), k -> new ArrayList<>()).add(p.manhattanName());
            }
        }
        for (Map.Entry<String, List<String>> e : owners.entrySet()) {
            if (e.getValue().size() > 1) {
                out.append("// Note: Manhattan area \"").append(e.getKey()).append("\" is defined by ")
                        .append(Integer.toString(e.getValue().size())).append(" heavymatics (")
                        .append(String.join(", ", e.getValue())).append("); the later definition wins.\n");
            }
        }
    }

    public static boolean isRunning() {
        return running != null;
    }

    /** Called every client tick: restarts the current scan if it was unexpectedly dropped while still in a world. */
    static void tick() {
        Job j = running;
        if (j == null || j.current == null || TerrainScanner.isScanning(j.current)) return;
        if (Minecraft.getInstance().level == null) return;
        if (++j.restarts <= 3) {
            j.startCurrent();
        } else {
            HeavymaticaMod.LOGGER.warn("folder export: skipping {} after repeated scan failures", j.current.presetName());
            j.next++;
            j.startNext();
        }
    }

    /** Drops a running folder export silently (disconnect). */
    static void cancel() {
        Job j = running;
        running = null;
        if (j != null) {
            try {
                j.sink.close();
            } catch (IOException ignored) {
            }
        }
    }

    private static final class Job {
        final String folderName;
        final List<HeavymaticPlacement> placements;
        final Path file;
        final ExportQueue.StreamingSink sink;
        int written;
        int next;
        int restarts;
        HeavymaticPlacement current;

        Job(String folderName, List<HeavymaticPlacement> placements, Path file, ExportQueue.StreamingSink sink) {
            this.folderName = folderName;
            this.placements = placements;
            this.file = file;
            this.sink = sink;
        }

        void startNext() {
            restarts = 0;
            if (next >= placements.size()) {
                current = null;
                finish(this);
                return;
            }
            current = placements.get(next);
            startCurrent();
        }

        void startCurrent() {
            HeavymaticPlacement p = current;
            TerrainScanner.start(p, scans -> {
                if (running != this || current != p) return;
                try {
                    sink.append('\n');
                    LlmExportText.writeTo(p, scans, sink);
                    written++;
                } catch (IOException e) {
                    HeavymaticaMod.LOGGER.warn("folder export write failed for {}", p.presetName(), e);
                }
                next++;
                startNext();
            });
        }
    }

    private static void finish(Job j) {
        running = null;
        try (ExportQueue.StreamingSink sink = j.sink) {
            long lines = sink.lineCount();
            String head = (j.sink.copiedToClipboard() ? "Copied " : "Saved ") + "folder " + j.folderName + ": "
                    + j.written + " heavymatics (" + lines + " lines)";
            if (sink.copiedToClipboard()) {
                Minecraft.getInstance().keyboardHandler.setClipboard(sink.clipboardText());
                ExportQueue.chat(head + ", also saved to " + j.file);
            } else {
                ExportQueue.chat(head + " to " + j.file + " (too large for clipboard)");
            }
        } catch (IOException e) {
            HeavymaticaMod.LOGGER.warn("could not finalize folder export", e);
            ExportQueue.chat("Saving folder export " + j.folderName + " failed: " + e.getMessage());
        } finally {
            ExportQueue.finishCurrent();
        }
    }
}
