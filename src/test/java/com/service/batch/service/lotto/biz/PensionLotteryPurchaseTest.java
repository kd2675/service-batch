package com.service.batch.service.lotto.biz;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

class PensionLotteryPurchaseTest {

    private static final List<String> ALL_GROUP_SET = List.of(
            "1123456", "2123456", "3123456", "4123456", "5123456"
    );

    @Test
    void parsesAllGroupsWithTheSameSixDigitNumber() {
        List<String> tickets = PensionLotteryPurchase.parseSelectedTickets(
                String.join(",", ALL_GROUP_SET), "5");

        assertThat(tickets).containsExactlyElementsOf(ALL_GROUP_SET);
    }

    @Test
    void rejectsDifferentNumbersAcrossGroups() {
        assertThatThrownBy(() -> PensionLotteryPurchase.validateAllGroupSet(List.of(
                "1123456", "2123456", "3123456", "4123456", "5654321"
        )))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("같은 6자리");
    }

    @Test
    void validatesACompleteReceiptAgainstTheSelectedTickets() {
        PensionLotteryPurchase.PurchaseReceipt receipt = PensionLotteryPurchase.validateReceipt(
                "구매가 완료되었습니다.",
                "제330회",
                "2026090412345678",
                "5,000원",
                "5매",
                "0매",
                List.of("1조 123456", "2조 123456", "3조 123456", "4조 123456", "5조 123456"),
                ALL_GROUP_SET
        );

        assertThat(receipt.round()).isEqualTo("330");
        assertThat(receipt.amount()).isEqualTo(5_000);
        assertThat(receipt.tickets()).containsExactlyElementsOf(ALL_GROUP_SET);
        assertThat(receipt.toMattermostMessage())
                .contains("연금복권720+ 구매 완료", "330회", "5,000원", "1조 123456", "5조 123456");
    }

    @Test
    void rejectsAPartialPurchaseReceipt() {
        assertThatThrownBy(() -> PensionLotteryPurchase.validateReceipt(
                "구매가 부분적으로 완료되었습니다.",
                "제330회",
                "2026090412345678",
                "4,000원",
                "4매",
                "1매",
                ALL_GROUP_SET.subList(0, 4),
                ALL_GROUP_SET
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("전부 완료되지 않았습니다");
    }

    @Test
    void rejectsReceiptNumbersThatDifferFromTheSelection() {
        assertThatThrownBy(() -> PensionLotteryPurchase.validateReceipt(
                "구매가 완료되었습니다.",
                "제330회",
                "2026090412345678",
                "5,000원",
                "5매",
                "0매",
                List.of("1조 654321", "2조 654321", "3조 654321", "4조 654321", "5조 654321"),
                ALL_GROUP_SET
        ))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("일치하지 않습니다");
    }

    @Test
    void validatesTheRoundAndPaymentBeforeSubmittingTheCurrentDesktopForm() {
        PensionLotteryPurchase.validateSelectionSummary("330", "5000");
    }

    @Test
    void rejectsAnUnexpectedPaymentBeforeSubmittingTheCurrentDesktopForm() {
        assertThatThrownBy(() -> PensionLotteryPurchase.validateSelectionSummary("330", "4000"))
                .isInstanceOf(IllegalStateException.class)
                .hasMessageContaining("결제 예정 금액");
    }
}
