package dev.berserk;

import com.google.gson.Gson;
import com.google.gson.GsonBuilder;

import java.io.IOException;
import java.nio.file.Files;
import java.nio.file.Path;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.stream.Collectors;
import java.util.stream.Stream;

/**
 * Profiles: every profile is its own set of macros plus the slot layout (macro names per slot,
 * RND ticks, randomize switch, selected slot). Record new macros in a fresh profile and the old
 * ones stay untouched; load any profile later from the PROFILES tab.
 *
 * Layout in config/berserk:
 *   macros/                          macros of the "default" profile (the old, pre-profile folder)
 *   profiles/default/profile.json    slot layout of "default"
 *   profiles/NAME/profile.json       slot layout of NAME
 *   profiles/NAME/macros/*.json      macros of NAME
 */
public final class ProfileStore {
    public static final String DEFAULT = "default";
    private static final Gson GSON = new GsonBuilder().setPrettyPrinting().create();

    private ProfileStore() {}

    /** The per-profile state that is saved next to the macros. */
    public static final class Snap {
        public String[] slots = new String[Config.SLOTS];
        public boolean[] randSel = new boolean[Config.SLOTS];
        public boolean randomize = false;
        public int activeSlot = 0;

        public Snap() {
            for (int i = 0; i < Config.SLOTS; i++) slots[i] = "";
        }

        void fix() {
            String[] s = new String[Config.SLOTS];
            boolean[] r = new boolean[Config.SLOTS];
            for (int i = 0; i < Config.SLOTS; i++) {
                s[i] = (slots != null && i < slots.length && slots[i] != null) ? slots[i] : "";
                r[i] = randSel != null && i < randSel.length && randSel[i];
            }
            slots = s;
            randSel = r;
            activeSlot = Math.max(0, Math.min(Config.SLOTS - 1, activeSlot));
        }

        /** Names of the macros in this profile, in slot order. */
        public List<String> macroNames() {
            List<String> out = new ArrayList<>();
            for (String n : slots) if (n != null && !n.isEmpty()) out.add(n);
            return out;
        }
    }

    // ------------------------------------------------------------------ paths

    private static Path root() {
        return Config.dir().resolve("profiles");
    }

    private static Path pdir(String name) {
        return root().resolve(name);
    }

    /** Folder that holds the macro files of a profile. */
    public static Path macroDir(String profile) {
        if (profile == null || profile.isEmpty() || profile.equals(DEFAULT)) return Config.dir().resolve("macros");
        return pdir(profile).resolve("macros");
    }

    public static String current() {
        String p = Config.I.profile;
        return (p == null || p.isEmpty()) ? DEFAULT : p;
    }

    public static String clean(String n) {
        n = n == null ? "" : n.replaceAll("[^A-Za-z0-9 _.\\-]", "_").trim();
        while (n.startsWith(".")) n = n.substring(1);
        return n.isEmpty() ? "" : n;
    }

    // ------------------------------------------------------------------ listing

    public static List<String> list() {
        List<String> out = new ArrayList<>();
        out.add(DEFAULT);
        try {
            Path r = root();
            if (Files.isDirectory(r)) {
                try (Stream<Path> s = Files.list(r)) {
                    out.addAll(s.filter(Files::isDirectory)
                            .map(p -> p.getFileName().toString())
                            .filter(n -> !n.equals(DEFAULT))
                            .sorted(String.CASE_INSENSITIVE_ORDER)
                            .collect(Collectors.toList()));
                }
            }
        } catch (Throwable ignored) {
        }
        return out;
    }

    public static boolean exists(String name) {
        for (String n : list()) if (n.equalsIgnoreCase(name)) return true;
        return false;
    }

    // ------------------------------------------------------------------ state

    private static Snap fromConfig() {
        Snap s = new Snap();
        s.slots = Config.I.slots.clone();
        s.randSel = Config.I.randSel.clone();
        s.randomize = Config.I.randomize;
        s.activeSlot = Config.I.activeSlot;
        s.fix();
        return s;
    }

    private static void apply(Snap s) {
        s.fix();
        Config.I.slots = s.slots.clone();
        Config.I.randSel = s.randSel.clone();
        Config.I.randomize = s.randomize;
        Config.I.activeSlot = s.activeSlot;
    }

    /** Writes the live slot layout into the current profile's file. Called from Config.save(). */
    public static void snapshot() {
        try {
            Path d = pdir(current());
            Files.createDirectories(d);
            Files.writeString(d.resolve("profile.json"), GSON.toJson(fromConfig()));
        } catch (Throwable t) {
            Berserk.LOG.warn("Could not save profile", t);
        }
    }

    /** Slot layout of any profile (the live one for the active profile). */
    public static Snap peek(String name) {
        if (name.equals(current())) return fromConfig();
        try {
            Path p = pdir(name).resolve("profile.json");
            if (Files.exists(p)) {
                Snap s = GSON.fromJson(Files.readString(p), Snap.class);
                if (s != null) {
                    s.fix();
                    return s;
                }
            }
        } catch (Throwable ignored) {
        }
        Snap s = new Snap();
        // a profile folder with macros but no layout file: fill the slots from its macro files
        try {
            Path md = macroDir(name);
            if (Files.isDirectory(md)) {
                try (Stream<Path> st = Files.list(md)) {
                    List<String> names = st.map(x -> x.getFileName().toString())
                            .filter(n -> n.endsWith(".json"))
                            .map(n -> n.substring(0, n.length() - 5))
                            .sorted().collect(Collectors.toList());
                    for (int i = 0; i < Config.SLOTS && i < names.size(); i++) s.slots[i] = names.get(i);
                }
            }
        } catch (Throwable ignored) {
        }
        return s;
    }

    // ------------------------------------------------------------------ actions

    /** Makes an empty profile. Returns its (cleaned) name, or null if the name is empty or taken. */
    public static String create(String raw) {
        String name = clean(raw);
        if (name.isEmpty() || exists(name)) return null;
        try {
            Files.createDirectories(macroDir(name));
            Files.writeString(pdir(name).resolve("profile.json"), GSON.toJson(new Snap()));
            return name;
        } catch (Throwable t) {
            Berserk.LOG.warn("Could not create profile", t);
            return null;
        }
    }

    /** Saves the current profile and loads another one. Only while no macro is recording / playing. */
    public static boolean switchTo(String name) {
        if (Engine.mode != Engine.Mode.IDLE || !exists(name)) return false;
        if (name.equals(current())) return true;
        snapshot();
        Snap s = peek(name);
        Config.I.profile = name;
        apply(s);
        Engine.macro = null;
        Config.save();
        return true;
    }

    /** Deletes a profile and all its macros. The default and the loaded profile cannot be deleted. */
    public static boolean delete(String name) {
        if (name.equals(DEFAULT) || name.equals(current())) return false;
        try {
            Path d = pdir(name);
            if (!Files.exists(d)) return false;
            try (Stream<Path> s = Files.walk(d)) {
                for (Path p : s.sorted(Comparator.reverseOrder()).collect(Collectors.toList())) {
                    try {
                        Files.deleteIfExists(p);
                    } catch (IOException ignored) {
                    }
                }
            }
            return true;
        } catch (Throwable t) {
            return false;
        }
    }
}
