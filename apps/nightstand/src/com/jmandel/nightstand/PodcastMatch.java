package com.jmandel.nightstand;

import android.media.browse.MediaBrowser.MediaItem;

import java.text.Normalizer;
import java.util.ArrayList;
import java.util.Comparator;
import java.util.List;
import java.util.Locale;

/** Ranks real subscriptions against likely letter sequences, including near-spellings. */
final class PodcastMatch {
    static String normalize(CharSequence s) {
        return Normalizer.normalize(s, Normalizer.Form.NFD).toUpperCase(Locale.ROOT)
                .replaceAll("[^\\p{L}\\p{N}]", "");
    }

    static List<Handwriting.Reading> sequences(List<List<Handwriting.Reading>> letters) {
        List<Handwriting.Reading> prefixes = List.of(new Handwriting.Reading("", 0));
        for (List<Handwriting.Reading> letter : letters) {
            prefixes = append(prefixes, letter);
        }
        return prefixes;
    }

    static List<Handwriting.Reading> append(List<Handwriting.Reading> prefixes, List<Handwriting.Reading> part) {
        if (prefixes.isEmpty()) return part;
        if (part.isEmpty()) part = List.of(new Handwriting.Reading("?", 1));
        List<Handwriting.Reading> expanded = new ArrayList<>();
        for (Handwriting.Reading prefix : prefixes) {
            for (Handwriting.Reading reading : part) {
                expanded.add(new Handwriting.Reading(prefix.text + reading.text, prefix.cost + reading.cost));
            }
        }
        return Handwriting.best(expanded, Handwriting.MAX_SEQUENCES);
    }

    static List<Handwriting.Reading> backspace(List<Handwriting.Reading> readings) {
        if (readings.isEmpty() || readings.get(0).text.codePointCount(0, readings.get(0).text.length()) <= 1) {
            return List.of();
        }
        List<Handwriting.Reading> shortened = new ArrayList<>();
        for (Handwriting.Reading r : readings) {
            int end = r.text.offsetByCodePoints(r.text.length(), -1);
            if (end > 0) shortened.add(new Handwriting.Reading(r.text.substring(0, end), r.cost));
        }
        return Handwriting.best(shortened, Handwriting.MAX_SEQUENCES);
    }

    private static final class Scored {
        final MediaItem show;
        final double cost;
        Scored(MediaItem show, double cost) { this.show = show; this.cost = cost; }
    }

    static List<MediaItem> find(List<Handwriting.Reading> sequences, List<MediaItem> feeds) {
        List<Scored> ranked = new ArrayList<>();
        for (MediaItem feed : feeds) {
            CharSequence title = feed.getDescription().getTitle();
            if (!feed.isBrowsable() || title == null) continue;
            String name = normalize(title);
            double best = Double.POSITIVE_INFINITY;
            for (Handwriting.Reading sequence : sequences) {
                String query = sequence.text;
                if (query.isEmpty()) continue;
                int edits = name.contains(query) ? 0 : substringDistance(query, name);
                if (edits > Math.min(2, query.length() / 3)) continue;
                double placement = name.equals(query) ? -0.2 : name.startsWith(query) ? 0 : 0.15;
                best = Math.min(best, sequence.cost + edits + placement);
            }
            if (Double.isFinite(best)) ranked.add(new Scored(feed, best));
        }
        ranked.sort(Comparator.comparingDouble(s -> s.cost));
        List<MediaItem> matches = new ArrayList<>();
        for (Scored s : ranked) {
            if (s.cost > ranked.get(0).cost + 1 || matches.size() == 5) break;
            matches.add(s.show);
        }
        return matches;
    }

    /** Edit distance to the best substring: partial titles can start and finish anywhere. */
    private static int substringDistance(String query, String title) {
        int[] prev = new int[title.length() + 1], row = new int[prev.length];
        for (int i = 1; i <= query.length(); i++) {
            row[0] = i;
            for (int j = 1; j <= title.length(); j++) {
                int substitution = prev[j-1] + (query.charAt(i-1) == title.charAt(j-1) ? 0 : 1);
                row[j] = Math.min(substitution, Math.min(prev[j] + 1, row[j-1] + 1));
            }
            int[] swap = prev; prev = row; row = swap;
        }
        int best = query.length();
        for (int cost : prev) best = Math.min(best, cost);
        return best;
    }
}
