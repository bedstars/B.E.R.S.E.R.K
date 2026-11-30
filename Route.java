package dev.berserk;

import com.google.gson.Gson;
import net.minecraft.client.Minecraft;
import org.lwjgl.PointerBuffer;
import org.lwjgl.system.MemoryStack;

import java.io.File;
import java.lang.reflect.InvocationTargetException;
import java.lang.reflect.Method;
import java.nio.file.Files;
import java.nio.file.Path;
import java.nio.file.StandardCopyOption;
import java.util.ArrayList;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Export macros to your PC / import macros from your PC.
 *
 * Uses the native file dialog that ships with Minecraft's LWJGL (tinyfd). It is looked up by reflection,
 * so if a system has no dialog available the mod still loads and falls back to plain folders:
 *   config/berserk/exports   - exported files are written here
 *   config/berserk/imports   - drop .json macro files here and press IMPORT
 * The dialog runs on its own thread so the game does not freeze while it is open.
 */
public final class MacroIO {
    private static final Gson GSON = new Gson();
    private static final String TFD = "org.lwjgl.util.tinyfd.TinyFileDialogs";
    private static volatile boolean busy = false;

    private MacroIO() {}

    // ------------------------------------------------------------------ public actions (call on the main thread)

    /** Export one macro (by name) to a .json file chosen in a save dialog. */
    public static void exportOne(Minecraft mc, String name) {
        if (name == null || name.isEmpty()) {
            say(mc, "cThis slot is empty - nothing to export");
            return;
        }
        final String macroName = MacroStore.clean(name);
        final Path dir = MacroStore.dir();
        run(mc, () -> {
            Path src = dir.resolve(macroName + ".json");
            if (!Files.exists(src)) {
                say(mc, "cMacro file not found: " + macroName);
                return;
            }
            String out;
            boolean fallback = false;
            try {
                out = saveDialog("Export macro", home() + File.separator + macroName + ".json");
            } catch (Throwable t) {
                fallback = true;
                out = Config.dir().resolve("exports").resolve(macroName + ".json").toString();
            }
            if (out == null || out.isBlank()) {
                say(mc, "7Export cancelled (no file chosen). Without a file dialog, files go to config/berserk/exports");
                return;
            }
            if (!out.toLowerCase().endsWith(".json")) out += ".json";
            Path dst = Path.of(out);
            if (dst.getParent() != null) Files.createDirectories(dst.getParent());
            Files.copy(src, dst, StandardCopyOption.REPLACE_EXISTING);
            say(mc, "aExported " + macroName + " -> " + dst + (fallback ? " (no file dialog on this system)" : ""));
        });
    }

    /** Export every macro of the current profile into a folder chosen in a folder dialog. */
    public static void exportAll(Minecraft mc) {
        final List<String> names = MacroStore.list();
        final Path dir = MacroStore.dir();
        final String profile = ProfileStore.current();
        if (names.isEmpty()) {
            say(mc, "cNo macros to export");
            return;
        }
        run(mc, () -> {
            String out;
            boolean fallback = false;
            try {
                out = folderDialog("Export all macros to...", home());
            } catch (Throwable t) {
                fallback = true;
                out = Config.dir().resolve("exports").resolve(profile).toString();
            }
            if (out == null || out.isBlank()) {
                say(mc, "7Export cancelled (no folder chosen). Without a file dialog, files go to config/berserk/exports");
                return;
            }
            Path dst = Path.of(out);
            Files.createDirectories(dst);
            int n = 0;
            for (String name : names) {
                Path src = dir.resolve(name + ".json");
                if (Files.exists(src)) {
                    Files.copy(src, dst.resolve(name + ".json"), StandardCopyOption.REPLACE_EXISTING);
                    n++;
                }
            }
            say(mc, "aExported " + n + " macro" + (n == 1 ? "" : "s") + " -> " + dst + (fallback ? " (no file dialog on this system)" : ""));
        });
    }

    /** Import one or more .json macro files into free slots of the current profile. */
    public static void importMacros(Minecraft mc) {
        if (Engine.mode != Engine.Mode.IDLE) {
            say(mc, "cStop the macro first");
            return;
        }
        run(mc, () -> {
            List<Path> files = new ArrayList<>();
            boolean fallback = false;
            String sel = null;
            try {
                sel = openDialog("Import macros");
            } catch (Throwable t) {
                fallback = true;
            }
            if (fallback) {
                Path in = Config.dir().resolve("imports");
                Files.createDirectories(in);
                try (Stream<Path> s = Files.list(in)) {
                    files = s.filter(p -> p.getFileName().toString().toLowerCase().endsWith(".json")).sorted().collect(Collectors.toList());
                }
                if (files.isEmpty()) {
                    say(mc, "cNo file dialog on this system. Put .json macros into config/berserk/imports and press IMPORT again");
                    return;
                }
            } else {
                if (sel == null || sel.isBlank()) {
                    say(mc, "7Import cancelled (no file chosen). Without a file dialog, use config/berserk/imports");
                    return;
                }
                for (String p : sel.split("\\|")) if (!p.isBlank()) files.add(Path.of(p));
            }

            // read + validate off the main thread
            final List<Macro> good = new ArrayList<>();
            final List<String> bases = new ArrayList<>();
            int bad = 0;
            for (Path p : files) {
                try {
                    Macro m = GSON.fromJson(Files.readString(p), Macro.class);
                    if (m == null || m.frames == null || m.frames.size() < 2 || m.events == null) {
                        bad++;
                        continue;
                    }
                    String base = p.getFileName().toString();
                    if (base.toLowerCase().endsWith(".json")) base = base.substring(0, base.length() - 5);
                    good.add(m);
                    bases.add(base);
                } catch (Throwable t) {
                    bad++;
                }
            }
            final int badF = bad;
            mc.execute(() -> place(mc, good, bases, badF));
        });
    }

    // ------------------------------------------------------------------ placing imported macros (main thread)

    private static void place(Minecraft mc, List<Macro> macros, List<String> bases, int bad) {
        int done = 0, noRoom = 0;
        for (int k = 0; k < macros.size(); k++) {
            int slot = freeSlot();
            if (slot < 0) {
                noRoom++;
                continue;
            }
            Macro m = macros.get(k);
            String base = MacroStore.clean(bases.get(k));
            String nm = base;
            int i = 2;
            while (Config.nameUsed(nm, -1) || Files.exists(MacroStore.dir().resolve(nm + ".json"))) nm = base + "-" + i++;
            m.name = nm;
            m.ticks = Math.max(0, m.frames.size() - 1);
            MacroStore.save(m);
            Config.I.slots[slot] = nm;
            done++;
        }
        Engine.macro = null;
        Config.save();
        StringBuilder sb = new StringBuilder();
        sb.append(done > 0 ? "a" : "c").append("Imported ").append(done).append(" macro").append(done == 1 ? "" : "s");
        if (noRoom > 0) sb.append(" - ").append(noRoom).append(" skipped, no empty slot (delete one first)");
        if (bad > 0) sb.append(" - ").append(bad).append(" file(s) were not valid macros");
        say(mc, sb.toString());
    }

    /** The selected slot if it is empty, otherwise the first empty slot, otherwise -1. */
    private static int freeSlot() {
        if (Config.I.slots[Config.I.activeSlot].isEmpty()) return Config.I.activeSlot;
        for (int i = 0; i < Config.SLOTS; i++) if (Config.I.slots[i].isEmpty()) return i;
        return -1;
    }

    // ------------------------------------------------------------------ plumbing

    private static void run(Minecraft mc, ThrowingRunnable r) {
        if (busy) {
            say(mc, "7A file dialog is already open");
            return;
        }
        busy = true;
        Thread t = new Thread(() -> {
            try {
                r.run();
            } catch (Throwable e) {
                Berserk.LOG.warn("Macro import/export failed", e);
                say(mc, "cFailed: " + e.getMessage());
            } finally {
                busy = false;
            }
        }, "berserk-io");
        t.setDaemon(true);
        t.start();
    }

    private interface ThrowingRunnable {
        void run() throws Throwable;
    }

    /** Chat-overlay message, always delivered on the main thread. */
    private static void say(Minecraft mc, String text) {
        mc.execute(() -> Msg.overlay(mc, Msg.S + text));
    }

    private static String home() {
        String h = System.getProperty("user.home");
        return h == null ? "." : h;
    }

    // ------------------------------------------------------------------ native dialogs (via reflection)

    private static Method tfd(String name, Class<?>... args) throws Throwable {
        return Class.forName(TFD).getMethod(name, args);
    }

    private static Object call(Method m, Object... args) throws Throwable {
        try {
            return m.invoke(null, args);
        } catch (InvocationTargetException e) {
            throw e.getCause() == null ? e : e.getCause();
        }
    }

    private static PointerBuffer jsonFilter(MemoryStack st) {
        PointerBuffer f = st.mallocPointer(1);
        f.put(st.UTF8("*.json"));
        f.flip();
        return f;
    }

    private static String saveDialog(String title, String defPath) throws Throwable {
        try (MemoryStack st = MemoryStack.stackPush()) {
            Method m = tfd("tinyfd_saveFileDialog", CharSequence.class, CharSequence.class, PointerBuffer.class, CharSequence.class);
            return (String) call(m, title, defPath, jsonFilter(st), "B.E.R.S.E.R.K macro (*.json)");
        }
    }

    private static String openDialog(String title) throws Throwable {
        try (MemoryStack st = MemoryStack.stackPush()) {
            Method m = tfd("tinyfd_openFileDialog", CharSequence.class, CharSequence.class, PointerBuffer.class, CharSequence.class, boolean.class);
            return (String) call(m, title, home() + File.separator, jsonFilter(st), "B.E.R.S.E.R.K macro (*.json)", true);
        }
    }

    private static String folderDialog(String title, String defPath) throws Throwable {
        Method m = tfd("tinyfd_selectFolderDialog", CharSequence.class, CharSequence.class);
        return (String) call(m, title, defPath);
    }
}
