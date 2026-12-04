package com.service.batch.service.news.search;

import com.service.batch.service.webhook.api.vo.WebhookEnum;
import org.junit.jupiter.api.Test;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatIllegalArgumentException;

class RecentNewsQueryTest {
    @Test
    void parsesSentencesAndKeepsExistingNewsSyntax() {
        RecentNewsQuery sentence = RecentNewsQuery.parse("$n 미국이 중국에 AI 칩을 못 팔게 하는 조치");
        assertThat(sentence.text()).isEqualTo("미국이 중국에 AI 칩을 못 팔게 하는 조치");
        assertThat(sentence.size()).isEqualTo(5);

        RecentNewsQuery and = RecentNewsQuery.parse("$news 삼성전자,HBM4 1 5");
        assertThat(and.requiredTerms()).containsExactly("삼성전자", "HBM4");
        assertThat(and.page()).isEqualTo(1);

        RecentNewsQuery phrase = RecentNewsQuery.parse("$n \"미국 중국\" 0 10");
        assertThat(phrase.requiredTerms()).containsExactly("미국 중국");

        assertThatIllegalArgumentException().isThrownBy(() -> RecentNewsQuery.parse("$n"));
        assertThatIllegalArgumentException().isThrownBy(() -> RecentNewsQuery.parse("$n 금리 -1 5"));
        assertThatIllegalArgumentException().isThrownBy(() -> RecentNewsQuery.parse("$n ,"));
    }

    @Test
    void rejectsPagesBeyondTheSearchApiWindow() {
        assertThat(RecentNewsQuery.parse("$n 금리 19 5").page()).isEqualTo(19);
        assertThatIllegalArgumentException().isThrownBy(() -> RecentNewsQuery.parse("$n 금리 20 5"));
    }

    @Test
    void doesNotAdvertiseTheArchivedNewsCommand() {
        assertThat(WebhookEnum.values()).extracting(WebhookEnum::getKey).doesNotContain("$oldNews");
        assertThat(WebhookEnum.values()).extracting(WebhookEnum::getShortKey).doesNotContain("$on");
    }
}
