package io.github.aniwar1.deepwork.runtime;

import java.text.Normalizer;
import java.util.Comparator;
import java.util.HashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.regex.Pattern;

final class PassageRanker {
    private static final Pattern TOKENS = Pattern.compile("\\p{IsHan}+|[[\\p{L}\\p{N}]&&[^\\p{IsHan}]]+");
    private static final Set<String> STOP = Set.of("the", "of", "and", "for", "is", "to", "in", "a", "how", "what",
            "的", "和", "在", "是", "了", "中", "与", "请", "有");

    private PassageRanker() {}

    static List<DocumentLibrary.Chunk> top(String query, List<DocumentLibrary.Chunk> chunks, int limit) {
        if (chunks.isEmpty()) {
            return List.of();
        }
        Set<String> terms = frequencies(query).keySet();
        if (terms.isEmpty()) {
            return List.of();
        }
        var passages = chunks.stream().map(chunk -> {
            String heading = chunk.locator().split(" · 字符 ", 2)[0];
            Map<String, Integer> frequency = frequencies(heading + "\n" + chunk.text());
            return new Indexed(chunk, frequency, frequency.values().stream().mapToInt(Integer::intValue).sum());
        }).toList();
        double averageLength = Math.max(1, passages.stream().mapToInt(Indexed::length).average().orElse(1));
        Map<String, Double> weights = new HashMap<>();
        for (String term : terms) {
            long matches = passages.stream().filter(item -> item.terms().containsKey(term)).count();
            weights.put(term, Math.log1p((passages.size() - matches + 0.5) / (matches + 0.5)));
        }
        List<String> specificTerms = terms.stream().filter(term -> term.codePointCount(0, term.length()) > 1).toList();
        boolean hasSpecificMatch = passages.stream().anyMatch(item -> hasMatch(item, specificTerms));
        return passages.stream().filter(item -> !hasSpecificMatch || hasMatch(item, specificTerms))
                .map(item -> new Scored(item.chunk(), score(item, weights, averageLength)))
                .filter(item -> item.score() > 0)
                .sorted(Comparator.comparingDouble(Scored::score).reversed().thenComparingInt(item -> item.chunk().ordinal()))
                .limit(limit).map(Scored::chunk).toList();
    }

    private static boolean hasMatch(Indexed item, List<String> terms) {
        return terms.stream().anyMatch(item.terms()::containsKey);
    }

    private static double score(Indexed item, Map<String, Double> weights, double averageLength) {
        double score = 0;
        double normalization = 1.2 * (0.25 + 0.75 * item.length() / averageLength);
        for (var term : weights.entrySet()) {
            int tf = item.terms().getOrDefault(term.getKey(), 0);
            // 中文双字匹配优先于孤立单字，仍保留单字召回。
            double specificity = term.getKey().codePointCount(0, term.getKey().length()) == 1 ? 0.25 : 1;
            score += specificity * term.getValue() * tf * 2.2 / (tf + normalization);
        }
        return score;
    }

    private static Map<String, Integer> frequencies(String text) {
        Map<String, Integer> frequency = new HashMap<>();
        var matcher = TOKENS.matcher(Normalizer.normalize(text, Normalizer.Form.NFKC).toLowerCase(Locale.ROOT));
        while (matcher.find()) {
            String token = matcher.group();
            if (Character.UnicodeScript.of(token.codePointAt(0)) == Character.UnicodeScript.HAN) {
                String previous = "";
                for (int code : token.codePoints().toArray()) {
                    String current = Character.toString(code);
                    count(frequency, current);
                    if (!previous.isEmpty()) {
                        count(frequency, previous + current);
                    }
                    previous = current;
                }
            } else {
                count(frequency, token);
            }
        }
        return frequency;
    }

    private static void count(Map<String, Integer> map, String term) {
        if (!STOP.contains(term) && term.length() <= 64) {
            map.merge(term, 1, Integer::sum);
        }
    }

    private record Indexed(DocumentLibrary.Chunk chunk, Map<String, Integer> terms, int length) {}
    private record Scored(DocumentLibrary.Chunk chunk, double score) {}
}
