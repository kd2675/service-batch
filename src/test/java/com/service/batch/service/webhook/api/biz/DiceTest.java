package com.service.batch.service.webhook.api.biz;

import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.ValueSource;

import java.util.Arrays;

import static org.assertj.core.api.Assertions.assertThat;

class DiceTest {
    @ParameterizedTest
    @ValueSource(strings = {"", "1", "5", "10"})
    void rollsExactlyTheRequestedNumberOfSixSidedDice(String argument) {
        String text = Dice.roll(argument);
        int[] rolls = Arrays.stream(text.substring(text.indexOf('[') + 1, text.indexOf(']')).split(", "))
                .mapToInt(Integer::parseInt).toArray();
        assertThat(rolls).hasSize(argument.isEmpty() ? 1 : Integer.parseInt(argument));
        assertThat(Arrays.stream(rolls).allMatch(n -> n >= 1 && n <= 6)).isTrue();
        assertThat(text).endsWith("합계 " + Arrays.stream(rolls).sum());
    }

    @ParameterizedTest
    @ValueSource(strings = {"0", "-1", "11", "2 2", "9999999999999999"})
    void rejectsInvalidCounts(String argument) {
        assertThat(Dice.roll(argument)).contains("사용법");
    }
}
