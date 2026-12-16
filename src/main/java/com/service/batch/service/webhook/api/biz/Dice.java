package com.service.batch.service.webhook.api.biz;

import java.util.Arrays;
import java.util.concurrent.ThreadLocalRandom;

final class Dice {
    private Dice() {}

    static String roll(String arguments) {
        if (arguments.matches("[0-9]{1,2} *개")) arguments = arguments.substring(0, arguments.length() - 1).strip();
        if (arguments.matches("0[1-9]")) arguments = arguments.substring(1);
        if (!arguments.isEmpty() && !arguments.matches("[1-9]|10")) {
            return "사용법 `$주사위` 또는 `$주사위 개수` (1~10개)";
        }
        int count = arguments.isEmpty() ? 1 : Integer.parseInt(arguments);
        int[] values = ThreadLocalRandom.current().ints(count, 1, 7).toArray();
        return "🎲 주사위 " + count + "개 " + Arrays.toString(values) + " · 합계 " + Arrays.stream(values).sum();
    }
}
