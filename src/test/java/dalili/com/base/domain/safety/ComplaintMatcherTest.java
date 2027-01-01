package dalili.com.base.domain.safety;

import org.junit.jupiter.api.Test;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

class ComplaintMatcherTest {

    private static final String[][] SAME = {
            {"stomach ache", "belly pain"},
            {"tightness in my chest", "chest pain"},
            {"head hurts", "migraine since monday"},
            {"short of breath", "trouble breathing at night"},
            {"throwing up", "fever and vomiting"},
            {"I can't breathe", "difficulty breathing"},
            {"pain in my left leg", "calf is sore"},
            {"ingrown toenail", "ingrown toenail again"}};

    private static final String[][] DIFFERENT = {
            {"stomach ache", "chest pain"},
            {"back pain", "headache"},
            {"routine refill", "routine refill"},
            {"follow up visit", "follow up visit"},
            {"fever", "no fever, rash"},
            {"denies chest pain, has a cough", "chest pain"},
            {"came back from holiday with a cough", "back pain"},
            {"", "headache"},
            {null, "headache"}};

    @Test
    void sameProblemInDifferentWordsMatches() {
        for (String[] pair : SAME) {
            assertTrue(ComplaintMatcher.isSameProblem(pair[0], pair[1]), pair[0] + " / " + pair[1]);
            assertTrue(ComplaintMatcher.isSameProblem(pair[1], pair[0]), pair[1] + " / " + pair[0]);
        }
    }

    @Test
    void differentProblemsDoNotMatch() {
        for (String[] pair : DIFFERENT) {
            assertFalse(ComplaintMatcher.isSameProblem(pair[0], pair[1]), pair[0] + " / " + pair[1]);
        }
    }
}
