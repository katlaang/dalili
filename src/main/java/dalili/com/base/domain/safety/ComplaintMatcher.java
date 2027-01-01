package dalili.com.base.domain.safety;

import java.util.Arrays;
import java.util.HashSet;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Locale;
import java.util.Map;
import java.util.Set;
import java.util.TreeSet;

/**
 * Decides whether two complaints describe the same problem, such as "stomach ache" and
 * "belly pain". Uses fixed word lists, so it runs offline and always gives the same answer.
 *
 * <p>English only. The word lists need review by a clinician before real use.</p>
 */
public final class ComplaintMatcher {

    private static final int MAX_GAP = 4;
    private static final int NEGATION_REACH = 3;
    /** Marks punctuation, so "no fever, rash" denies the fever but not the rash. */
    private static final String BREAK = "|";

    private static final Set<String> NEGATIONS = Set.of("no", "not", "denies", "denied", "without", "never");

    private static final Set<String> PAIN = Set.of("pain", "pains", "painful", "ache", "aches", "aching", "hurt",
            "hurts", "hurting", "sore", "cramp", "cramps", "cramping", "tight", "tightness", "pressure", "burning");

    /** A place on the body counts only when a pain word is close to it. */
    private static final Map<String, Set<String>> PAIN_PLACES = new LinkedHashMap<>();

    /** Phrases that name the problem by themselves. */
    private static final Map<String, List<String>> PHRASES = new LinkedHashMap<>();

    static {
        PAIN_PLACES.put("abdominal pain", Set.of("stomach", "belly", "tummy", "abdomen", "abdominal"));
        PAIN_PLACES.put("chest pain", Set.of("chest"));
        PAIN_PLACES.put("headache", Set.of("head"));
        PAIN_PLACES.put("back pain", Set.of("back"));
        PAIN_PLACES.put("throat pain", Set.of("throat"));
        PAIN_PLACES.put("leg pain", Set.of("leg", "legs", "calf", "thigh"));
        PAIN_PLACES.put("ear pain", Set.of("ear", "ears"));
        PAIN_PLACES.put("tooth pain", Set.of("tooth", "teeth"));

        PHRASES.put("abdominal pain", List.of("stomachache", "bellyache"));
        PHRASES.put("headache", List.of("headache", "headaches", "migraine", "migraines"));
        PHRASES.put("back pain", List.of("backache"));
        PHRASES.put("ear pain", List.of("earache"));
        PHRASES.put("tooth pain", List.of("toothache"));
        PHRASES.put("breathing difficulty", List.of("short of breath", "shortness of breath", "trouble breathing",
                "difficulty breathing", "hard to breathe", "cannot breathe", "can t breathe", "breathless", "wheezing"));
        PHRASES.put("fever", List.of("fever", "fevers", "feverish", "high temperature"));
        PHRASES.put("vomiting", List.of("vomiting", "vomit", "vomited", "throwing up", "threw up"));
        PHRASES.put("nausea", List.of("nausea", "nauseous", "nauseated"));
        PHRASES.put("diarrhea", List.of("diarrhea", "diarrhoea", "loose stool", "loose stools"));
        PHRASES.put("dizziness", List.of("dizzy", "dizziness", "lightheaded", "light headed"));
        PHRASES.put("fainting", List.of("fainted", "fainting", "passed out", "blacked out"));
        PHRASES.put("cough", List.of("cough", "coughing", "coughs"));
        PHRASES.put("rash", List.of("rash", "rashes", "hives"));
        PHRASES.put("palpitations", List.of("palpitations", "heart racing", "racing heart"));
        PHRASES.put("seizure", List.of("seizure", "seizures", "convulsion", "convulsions"));
        PHRASES.put("weakness", List.of("weakness", "numbness", "numb"));
    }

    /** Words that do not describe a problem, so sharing them means nothing. */
    private static final Set<String> FILLER = Set.of("a", "an", "the", "and", "or", "of", "in", "on", "my", "i", "is",
            "am", "has", "have", "had", "for", "with", "since", "day", "days", "week", "weeks", "very", "some", "it",
            "still", "again", "bad", "mild", "severe", "left", "right", "feel", "feels", "feeling", "patient", "visit",
            "follow", "up", "followup", "appointment", "routine", "refill", "check", "checkup", "review", "results",
            BREAK, "not", "no", "new", "same", "problem", "pain", "unwell", "sick");

    private ComplaintMatcher() {
    }

    public static boolean isSameProblem(String first, String second) {
        Set<String> a = problems(first);
        Set<String> b = problems(second);
        if (a.isEmpty() && b.isEmpty()) {
            return shareMostWords(first, second);
        }
        a.retainAll(b);
        return !a.isEmpty();
    }

    /** The known problems named in the text, leaving out denied ones such as "no fever". */
    public static Set<String> problems(String text) {
        List<String> words = words(text);
        Set<String> found = new TreeSet<>();

        PHRASES.forEach((problem, phrases) -> {
            for (String phrase : phrases) {
                List<String> target = List.of(phrase.split(" "));
                for (int i = 0; i + target.size() <= words.size(); i++) {
                    if (words.subList(i, i + target.size()).equals(target) && !isDenied(words, i)) {
                        found.add(problem);
                    }
                }
            }
        });

        PAIN_PLACES.forEach((problem, places) -> {
            for (int i = 0; i < words.size(); i++) {
                if (!places.contains(words.get(i))) continue;
                for (int j = Math.max(0, i - MAX_GAP); j < Math.min(words.size(), i + MAX_GAP + 1); j++) {
                    if (PAIN.contains(words.get(j)) && !isDenied(words, Math.min(i, j))) {
                        found.add(problem);
                    }
                }
            }
        });
        return found;
    }

    private static boolean isDenied(List<String> words, int position) {
        for (int i = position - 1; i >= Math.max(0, position - NEGATION_REACH); i--) {
            if (words.get(i).equals(BREAK)) return false;
            if (NEGATIONS.contains(words.get(i))) return true;
        }
        return false;
    }

    /** For problems not in the lists, such as "ingrown toenail". */
    private static boolean shareMostWords(String first, String second) {
        Set<String> a = new HashSet<>(words(first));
        Set<String> b = new HashSet<>(words(second));
        a.removeAll(FILLER);
        b.removeAll(FILLER);
        if (a.isEmpty() || b.isEmpty()) return false;
        Set<String> shared = new HashSet<>(a);
        shared.retainAll(b);
        return shared.size() * 2 >= Math.max(a.size(), b.size()) && !shared.isEmpty();
    }

    private static List<String> words(String text) {
        if (text == null || text.isBlank()) return List.of();
        String normalized = text.toLowerCase(Locale.ROOT)
                .replaceAll("[.,;:!?\\n]+|\\bbut\\b", " " + BREAK + " ")
                .replaceAll("[^\\p{L}\\p{N}" + BREAK + "]+", " ").trim();
        return normalized.isEmpty() ? List.of() : Arrays.asList(normalized.split(" "));
    }
}
