package dalili.com.base.domain.policy;

import java.util.ArrayList;
import java.util.Collection;
import java.util.Comparator;
import java.util.List;
import java.util.regex.Matcher;
import java.util.regex.Pattern;
import java.util.stream.Collectors;

/**
 * Finds symptoms the patient clearly says they do not have, such as "denies difficulty breathing".
 *
 * <p>Based on the idea behind NegEx (Chapman et al., 2001), a published method for clinical notes,
 * but much stricter. The denial must come directly before the symptom, and nothing may qualify it.
 * Unclear wording still counts as a symptom, because a false alarm is safer than a missed
 * emergency. English only, so Swahili text is never treated as a denial.</p>
 */
final class DeniedSymptoms {

    private static final int FLAGS = Pattern.CASE_INSENSITIVE;

    /** "Diabetes: no difficulty breathing" answers the form question, so "no" after a colon is ignored. */
    private static final String DENIAL = "(?<!\\bnot[ \\t])(?<!n't[ \\t])"
            + "\\b(?:denies|denied|denying|without|negative for|(?<!:)(?<!:[ \\t])no)"
            + "(?:[ \\t]+(?:any|having|history of|signs? of|symptoms? of))*[ \\t]+";

    /** "No seizure until today" and "no difficulty breathing at rest" are not clear denials. */
    private static final String NOT_QUALIFIED = "(?!\\W*(?:until|till|before|since|except|unless|at|when|while|"
            + "yesterday|earlier|previously|yes)\\b)"
            + "(?=[ \\t]*(?:$|[.,;:!?)\\r\\n]|-|(?:but|and|reported|noted|currently)\\b))";

    private final Pattern pattern;

    DeniedSymptoms(Collection<String> symptoms) {
        String any = symptoms.stream()
                .sorted(Comparator.comparingInt(String::length).reversed())
                .map(s -> Pattern.quote(s).replace(" ", "\\E[ \\t]+\\Q"))
                .collect(Collectors.joining("|", "\\b(?:", ")\\b"));
        this.pattern = Pattern.compile(
                DENIAL + "(?<denied>" + any + "(?:[ \\t]+n?or[ \\t]+" + any + ")*)" + NOT_QUALIFIED, FLAGS);
    }

    /**
     * Replaces each denied symptom with "(denied)". The same symptom stated elsewhere still counts.
     * The marker is never blank, because a blank symptom would match every symptom cluster.
     */
    String remove(String text) {
        if (text == null) return null;
        Matcher matcher = pattern.matcher(text);
        StringBuilder result = new StringBuilder();
        int from = 0;
        while (matcher.find()) {
            result.append(text, from, matcher.start("denied")).append("(denied)");
            from = matcher.end("denied");
        }
        return result.append(text.substring(from)).toString();
    }

    List<String> find(String text) {
        List<String> found = new ArrayList<>();
        if (text == null) return found;
        Matcher matcher = pattern.matcher(text);
        while (matcher.find()) found.add(matcher.group("denied").toLowerCase());
        return found;
    }
}
