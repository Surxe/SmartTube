package com.liskovsoft.smartyoutubetv2.common.misc.games;

import java.util.ArrayList;
import java.util.Collections;
import java.util.HashMap;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Matcher;
import java.util.regex.Pattern;

/**
 * Works out which game each video of a channel is about. YouTube doesn't tell, so this combines the title,
 * tags, description and the neighbouring videos. Plain Java: no Android dependencies.
 */
public class GameClassifier {
    /** "Title (Game)" or "Title | Game" */
    private static final Pattern SUFFIX = Pattern.compile("(?:\\(([^()]+)\\)|\\|\\s*([^|]+))\\s*$");
    private static final Pattern STEAM = Pattern.compile("store\\.steampowered\\.com/app/\\d+/([^/\\s?]+)");
    private static final Pattern HASHTAG = Pattern.compile("#(\\w+)");
    private static final Pattern TRAILING_NUMBER = Pattern.compile("[\\s#]+\\d+$");
    private static final Pattern AD_MARK = Pattern.compile("(?i)#(ad|sponsored)\\b");
    private static final Pattern SPONSORED = Pattern.compile("(?i)^sponsored\\s+");
    private static final int MIN_SUFFIX_REPEATS = 2; // in different titles
    private static final float SUFFIX_HABIT = 0.6f;
    private static final int NEIGHBOURS = 3;

    public static class Item {
        public final String title;
        public final List<String> tags;
        public final String description;

        public Item(String title, List<String> tags, String description) {
            this.title = title != null ? title : "";
            this.tags = tags != null ? tags : Collections.<String>emptyList();
            this.description = description != null ? description : "";
        }
    }

    /** Normalized alias -> game name */
    private final Map<String, String> mAliases = new LinkedHashMap<>();

    public GameClassifier(List<String> gameLines) {
        for (String line : gameLines) {
            if (line.trim().isEmpty() || line.startsWith("#")) {
                continue;
            }
            String[] names = line.split("\\|");
            for (String name : names) {
                mAliases.put(normalize(name), names[0].trim());
            }
        }
    }

    /**
     * @param items videos of one channel, newest first
     * @return a game for each video, null when unknown
     */
    public List<String> classify(List<Item> items) {
        int size = items.size();
        List<String> suffixes = new ArrayList<>(size);
        Map<String, Integer> suffixCount = new HashMap<>();
        Set<String> seenTitles = new HashSet<>();
        int withSuffix = 0;

        for (Item item : items) {
            String suffix = suffixOf(item.title);
            suffixes.add(suffix);
            if (suffix != null) {
                withSuffix++;
                // Streams are often uploaded several times under one title
                if (seenTitles.add(item.title) || !suffixCount.containsKey(normalize(suffix))) {
                    increment(suffixCount, normalize(suffix));
                }
            }
        }

        // The channel puts the game in every title, so trust it even when seen once
        boolean suffixHabit = withSuffix >= size * SUFFIX_HABIT && maxOf(suffixCount) >= MIN_SUFFIX_REPEATS;

        List<String> result = new ArrayList<>(size);
        // Series such as a podcast say nothing about the videos around them
        Set<Integer> series = new HashSet<>();

        for (int i = 0; i < size; i++) {
            Item item = items.get(i);
            String suffix = suffixes.get(i);
            boolean repeats = suffix != null && suffixCount.get(normalize(suffix)) >= MIN_SUFFIX_REPEATS;

            String game = suffix != null ? findAlias(suffix) : null;
            if (game == null && suffixHabit) {
                game = suffix;
            }
            if (game == null) {
                game = findAlias(item.title);
            }
            if (game == null) {
                game = steamGame(item.description);
            }
            if (game == null) {
                game = mostMentioned(item);
            }
            if (game == null && repeats) {
                game = suffix;
                series.add(i);
            }
            result.add(game);
        }

        return fillFromNeighbours(mergeSpellings(result), series);
    }

    /** The title names a known game, so tags and description aren't needed */
    public boolean isTitleEnough(String title) {
        return title != null && findAlias(title) != null;
    }

    public boolean isDetailsEnough(Item item) {
        return steamGame(item.description) != null || mostMentioned(item) != null;
    }

    /** An unnamed video between videos of one game is most likely the same game */
    private List<String> fillFromNeighbours(List<String> games, Set<Integer> series) {
        List<String> result = new ArrayList<>(games);

        for (int i = 0; i < games.size(); i++) {
            if (games.get(i) != null) {
                continue;
            }

            Set<String> around = new HashSet<>();
            int found = collect(games, series, i, -1, around) + collect(games, series, i, 1, around);

            if (around.size() == 1 && found >= NEIGHBOURS) {
                result.set(i, around.iterator().next());
            }
        }

        return result;
    }

    private static int collect(List<String> games, Set<Integer> series, int from, int step, Set<String> out) {
        int found = 0;
        for (int i = from + step; i >= 0 && i < games.size() && found < NEIGHBOURS; i += step) {
            if (games.get(i) != null && !series.contains(i)) {
                out.add(games.get(i));
                found++;
            }
        }
        return found;
    }

    /** "Punch Upon A Time" and "Punch Upon a Time" are the same game */
    private static List<String> mergeSpellings(List<String> games) {
        Map<String, String> first = new HashMap<>();
        List<String> result = new ArrayList<>(games.size());
        for (String game : games) {
            if (game == null) {
                result.add(null);
                continue;
            }
            String key = normalize(game);
            if (!first.containsKey(key)) {
                first.put(key, game);
            }
            result.add(first.get(key));
        }
        return result;
    }

    /** The parts of a description that classify() looks at. Keeps the cache small. */
    public static String relevantPart(String description) {
        StringBuilder result = new StringBuilder();
        for (Pattern pattern : new Pattern[]{STEAM, HASHTAG}) {
            Matcher matcher = pattern.matcher(description);
            while (matcher.find()) {
                result.append(matcher.group()).append(' ');
            }
        }
        return result.toString();
    }

    private static String suffixOf(String title) {
        Matcher matcher = SUFFIX.matcher(title);
        if (!matcher.find()) {
            return null;
        }
        String suffix = matcher.group(1) != null ? matcher.group(1) : matcher.group(2);
        suffix = SPONSORED.matcher(AD_MARK.matcher(suffix).replaceAll("").trim()).replaceFirst("");
        suffix = TRAILING_NUMBER.matcher(suffix.trim()).replaceAll("").trim();
        return normalize(suffix).trim().isEmpty() ? null : suffix;
    }

    /** Several links are usually a list of sponsors or other games */
    private String steamGame(String description) {
        Set<String> names = new HashSet<>();
        Matcher matcher = STEAM.matcher(description);
        while (matcher.find()) {
            names.add(matcher.group(1).replace('_', ' ').trim());
        }
        if (names.size() != 1) {
            return null;
        }
        String name = names.iterator().next();
        String known = findAlias(name);
        return known != null ? known : name;
    }

    /** The longest alias wins: "legends of runeterra" over "runeterra" */
    private String findAlias(String text) {
        String normalized = normalize(text);
        String best = null;
        for (String alias : mAliases.keySet()) {
            if (normalized.contains(alias) && (best == null || alias.length() > best.length())) {
                best = alias;
            }
        }
        return best != null ? mAliases.get(best) : null;
    }

    /** Tags often name related games too, so take the one named by most of them */
    private String mostMentioned(Item item) {
        List<String> tags = new ArrayList<>(item.tags);
        Matcher matcher = HASHTAG.matcher(item.description);
        while (matcher.find()) {
            tags.add(matcher.group(1));
        }

        Map<String, Integer> count = new LinkedHashMap<>();
        for (String tag : tags) {
            String game = findAlias(tag);
            if (game != null) {
                increment(count, game);
            }
        }

        String best = null;
        for (Map.Entry<String, Integer> entry : count.entrySet()) {
            if (best == null || entry.getValue() > count.get(best)) {
                best = entry.getKey();
            }
        }
        return best;
    }

    /** Lower case words with a space around each, so that contains() matches whole words */
    private static String normalize(String text) {
        return " " + text.toLowerCase(Locale.ROOT).replaceAll("[^\\p{L}\\p{N}]+", " ").trim() + " ";
    }

    private static void increment(Map<String, Integer> count, String key) {
        Integer old = count.get(key);
        count.put(key, old != null ? old + 1 : 1);
    }

    private static int maxOf(Map<String, Integer> count) {
        return count.isEmpty() ? 0 : Collections.max(count.values());
    }
}
