package kr.touchrobot.lab;

import java.text.Normalizer;
import java.util.Locale;
import java.util.regex.Pattern;

final class VoiceCommand {
    static final int UNKNOWN = -1;
    static final int STOP = -2;
    static final int WAKE = -3;

    private static final String[] COLORS = {
        "파랑|파란|파랗|푸른|푸르스름한|파르스름한|푸르|청색|블루|(?<![a-z])blue(?![a-z])",
        "초록빛|초록|녹색|녹빛|풀빛|연둣빛|연두|그린|(?<![a-z])green(?![a-z])",
        "빨강|빨간|빨갛|붉은|붉게|붉그스름한|붉으스름한|붉스름한|불그스름한|빨그스름한|불그죽죽한|발그레한|붉그레한|붉|적색|레드|(?<![a-z])red(?![a-z])"
    };
    private static final Pattern ACTION = Pattern.compile("눌러|누르기|선택|터치|클릭|탭해");
    private static final Pattern NEGATION = Pattern.compile("누르지|눌러선안|하지마|하지않|안눌러|안누르|말고|아니라|취소");
    private static final Pattern WAKE_WORDS = Pattern.compile("혁아|하이혁(?:아)?|탭핀아?|하이탭핀(?:아)?");
    private static final Pattern STOP_WORDS = Pattern.compile(
            "(?:음성|마이크)(?:인식|입력|듣기)?(?:꺼(?:줘|주세요)?|끄기|그만(?:해|해줘)?|중지)");

    static int parse(String phrase) {
        if (phrase == null) return UNKNOWN;
        String compact = Normalizer.normalize(phrase, Normalizer.Form.NFKC)
                .toLowerCase(Locale.ROOT).replaceAll("[^가-힣a-z0-9]", "");
        if (WAKE_WORDS.matcher(compact).matches()) return WAKE;
        if (STOP_WORDS.matcher(compact).matches()) return STOP;
        if (NEGATION.matcher(compact).find()) return UNKNOWN;

        int color = UNKNOWN;
        for (int i = 0; i < COLORS.length; i++) {
            if (!compact.matches(".*(?:" + COLORS[i] + ").*")) continue;
            if (color != UNKNOWN) return UNKNOWN;
            color = i;
        }
        if (color == UNKNOWN) return UNKNOWN;
        boolean shortCommand = compact.matches("(?:" + COLORS[color] + ")(?:색|색깔)?(?:버튼)?");
        return shortCommand || ACTION.matcher(compact).find() ? color : UNKNOWN;
    }

    private VoiceCommand() {}
}
