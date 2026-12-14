package kr.touchrobot.lab;

import java.text.Normalizer;
import java.util.List;
import java.util.Locale;
import java.util.regex.Pattern;

final class VoiceCommand {
    static final int UNKNOWN = -1;
    static final int STOP = -2;
    static final int WAKE = -3;
    static final int HOME = -4;
    static final int AMBIGUOUS = -5;
    private static final int BLOCKED = -6;
    private static final int MAX_ALTERNATIVES = 5;
    private static final float CONFIDENCE_MARGIN = .15f;

    record Match(int command, String phrase, boolean addressed) {}
    private record Reading(int command, int targetHint, boolean explicit, boolean addressed) {}

    private static final String[] KOREAN_COLORS = {
        "파랑|파란|파랗|푸른|푸르스름한|파르스름한|푸르|청색|하늘색|하늘빛|블루",
        "초록빛|초록|녹색|녹빛|풀빛|연둣빛|연두|그린",
        "빨강|빨간|빨갛|붉은|붉게|붉그스름한|붉으스름한|붉스름한|불그스름한|빨그스름한|불그죽죽한|발그레한|붉그레한|붉|적색|레드"
    };
    private static final String[] ENGLISH_COLORS = {"blue", "green", "red"};
    private static final Pattern[] COLOR = new Pattern[KOREAN_COLORS.length];
    private static final Pattern[] SHORT_COLOR = new Pattern[KOREAN_COLORS.length];
    private static final Pattern[] ENGLISH_COLOR = new Pattern[KOREAN_COLORS.length];
    static {
        for (int i = 0; i < COLOR.length; i++) {
            String korean = KOREAN_COLORS[i];
            String english = ENGLISH_COLORS[i];
            COLOR[i] = Pattern.compile(korean);
            SHORT_COLOR[i] = Pattern.compile(
                    "(?:제발|부탁해|지금|이번엔)?(?:"
                    + korean + "|" + english + ")(?:색깔|색상|색)?(?:을|를)?"
                    + "(?:버튼|button|버턴|버튼을|버튼좀|버튼한번)?(?:좀|한번|부탁해|주세요|줘)?");
            ENGLISH_COLOR[i] = Pattern.compile("(?<![a-z])" + english + "(?![a-z])");
        }
    }

    private static final Pattern ACTION = Pattern.compile(
            "눌러|눌러요|눌러봐|누르(?:세요|자|고싶|기|도록)|누를래|누를수있"
            + "|선택|터치|클릭|탭|찍어|콕눌러|콕찍어|건드려|눌려줘");
    private static final Pattern ENGLISH_ACTION = Pattern.compile("\\b(?:press|tap|click|select)\\b");
    private static final Pattern BLOCK = Pattern.compile(
            "누르지|눌러선안|누르면안|하지(?:는)?마|하지않|하지말|안눌|안누르|안해"
            + "|돌아가지마|복귀하지|가지마|말고|아니라|취소|멈춰"
            + "|뭐야|뭐지|어디|왜|어떻게|눌렀|눌린|클릭했|터치했|누르면|선택하면|클릭하면|터치하면|탭하면|잘되");
    private static final Pattern ENGLISH_BLOCK = Pattern.compile(
            "\\b(?:no|not|don't|dont|never|cancel|instead|why|where|what)\\b");
    private static final Pattern HOME_LOCATION = Pattern.compile(
            "원점|원위치|원상|제자리|(?:처음|시작|원래)(?:장소|자리|위치|지점)|홈(?:위치|포지션|으로|에)|처음으로|원래대로");
    private static final Pattern HOME_ACTION = Pattern.compile("복귀|돌아|되돌|이동|가(?:줘|주세요|자|봐|세요|게)?$|보내|맞춰|놓아|놔|와(?:줘|주세요)?$");
    private static final Pattern SHORT_HOME = Pattern.compile(
            "(?:원점|원위치|제자리|시작위치|처음자리|처음위치|홈|홈위치)(?:으로|로)?(?:해(?:줘|주세요)?|좀)?");
    private static final Pattern ENGLISH_HOME = Pattern.compile("\\b(?:go|return|move)\\s+(?:back\\s+)?(?:to\\s+)?home\\b");
    private static final Pattern WAKE_WORDS = Pattern.compile("^(?:하이혁아?|혁아|탭핀아|하이탭핀|로봇아)");
    private static final Pattern WAKE_ACTION = Pattern.compile("(?:음성|마이크)(?:인식|입력|듣기)?(?:켜|켜줘|켜주세요|시작|시작해줘)");
    private static final Pattern STOP_WORDS = Pattern.compile(
            "(?:음성|마이크)(?:인식|입력|듣기)?(?:꺼(?:줘|주세요)?|끄기|그만(?:해|해줘)?|중지)");

    private static Reading read(String phrase) {
        if (phrase == null) return new Reading(UNKNOWN, UNKNOWN, false, false);
        String normalized = Normalizer.normalize(phrase, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replace('’', '\'');
        String compact = normalized.replaceAll("[^가-힣a-z0-9]", "");
        var wake = WAKE_WORDS.matcher(compact);
        boolean addressed = wake.find();
        if (addressed) compact = compact.substring(wake.end());
        if ((addressed && compact.isEmpty()) || WAKE_ACTION.matcher(compact).matches()) {
            return new Reading(WAKE, UNKNOWN, true, addressed);
        }
        if (STOP_WORDS.matcher(compact).matches()) return new Reading(STOP, UNKNOWN, true, addressed);
        if (BLOCK.matcher(compact).find() || ENGLISH_BLOCK.matcher(normalized).find()) {
            return new Reading(BLOCKED, UNKNOWN, false, addressed);
        }
        boolean mentionsHome = HOME_LOCATION.matcher(compact).find();
        boolean home = ENGLISH_HOME.matcher(normalized).find()
                || (mentionsHome && HOME_ACTION.matcher(compact).find());
        int color = UNKNOWN;
        for (int i = 0; i < COLOR.length; i++) {
            if (!COLOR[i].matcher(compact).find() && !ENGLISH_COLOR[i].matcher(normalized).find()) continue;
            if (color != UNKNOWN) return new Reading(AMBIGUOUS, UNKNOWN, false, addressed);
            color = i;
        }
        if (home && color != UNKNOWN) return new Reading(AMBIGUOUS, UNKNOWN, false, addressed);
        if (home) return new Reading(HOME, HOME, true, addressed);
        if (SHORT_HOME.matcher(compact).matches()) return new Reading(HOME, HOME, false, addressed);
        boolean explicit = ACTION.matcher(compact).find() || ENGLISH_ACTION.matcher(normalized).find();
        if (color == UNKNOWN) return new Reading(UNKNOWN, mentionsHome ? HOME : UNKNOWN, explicit, addressed);
        int command = explicit || SHORT_COLOR[color].matcher(compact).matches() ? color : UNKNOWN;
        return new Reading(command, color, explicit, addressed);
    }

    static Match choose(List<String> phrases, float[] scores) {
        if (phrases == null || phrases.isEmpty()) return new Match(UNKNOWN, null, false);
        String first = phrases.get(0);
        Reading primary = read(first);
        if (primary.command == BLOCKED || primary.command == AMBIGUOUS) {
            return new Match(primary.command == BLOCKED ? UNKNOWN : AMBIGUOUS, first, primary.addressed);
        }
        if (primary.command == STOP || primary.command == WAKE) {
            return new Match(primary.command, first, primary.addressed);
        }
        int selectedIndex = 0;
        Reading selected = primary;
        for (int i = 1; i < Math.min(MAX_ALTERNATIVES, phrases.size()); i++) {
            Reading candidate = read(phrases.get(i));
            if (candidate.command == UNKNOWN || candidate.command == BLOCKED || candidate.command == AMBIGUOUS) continue;
            if (primary.command == UNKNOWN && primary.targetHint != UNKNOWN
                    && candidate.command != primary.targetHint) continue;
            if (selected.command == UNKNOWN) {
                if (!candidate.explicit && candidate.command != primary.targetHint) continue;
                if (primary.targetHint == UNKNOWN && !primary.explicit && !confident(scores, i)) continue;
                selectedIndex = i;
                selected = candidate;
            } else if (candidate.command != selected.command && comparable(scores, selectedIndex, i)) {
                return new Match(AMBIGUOUS, first, primary.addressed);
            }
        }
        return new Match(selected.command, phrases.get(selectedIndex), primary.addressed);
    }

    private static boolean confident(float[] scores, int index) {
        return scores != null && index < scores.length && Float.isFinite(scores[index]) && scores[index] >= .45f;
    }

    private static boolean comparable(float[] scores, int chosen, int alternative) {
        if (scores == null || scores.length <= Math.max(chosen, alternative)) return true;
        float first = scores[chosen], second = scores[alternative];
        return first < 0 || second < 0 || !Float.isFinite(first) || !Float.isFinite(second)
                || first - second < CONFIDENCE_MARGIN;
    }

    private VoiceCommand() {}
}
