package com.service.batch.hotdeal;

import com.service.batch.database.batch.MySqlNamedLock;
import com.service.batch.database.crawling.entity.HotdealAlimEntity;
import com.service.batch.database.crawling.repository.HotdealAlimEntityREP;
import com.service.batch.service.webhook.api.vo.MemberEnum;
import com.service.batch.utils.MattermostTable;
import lombok.RequiredArgsConstructor;
import org.springframework.dao.CannotAcquireLockException;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;

import java.sql.SQLException;
import java.util.Arrays;
import java.util.Comparator;
import java.util.List;

@Service
@RequiredArgsConstructor
class HotdealSubscriptions {
    private static final int MAX_RULES = 10;
    private static final String SELF_ONLY = "본인의 알림만 관리할 수 있습니다. 대상 이름을 빼고 입력해 주세요.";
    private final HotdealAlimEntityREP rules;
    private final MySqlNamedLock lock;

    @Transactional("crawlingTransactionManager")
    public String add(MemberEnum member, String input) {
        // Old $hi commands had an explicit recipient. Never let the text select another person.
        int space = input.lastIndexOf(' ');
        if (space > 0 && !input.startsWith("\"") && !input.startsWith("'")) {
            String target = input.substring(space + 1);
            if (Arrays.stream(MemberEnum.values()).anyMatch(m -> target.equals(m.getTarget()))) {
                if (!member.getTarget().equals(target)) return SELF_ONLY;
                input = input.substring(0, space);
            }
        }
        var keyword = HotdealQuery.unquote(input);
        var terms = HotdealQuery.keywords(keyword);
        lock(member);
        var current = active(member);
        for (var rule : current) {
            if (terms.equals(HotdealQuery.storedKeywords(rule.getKeyword())))
                return "이미 등록한 키워드입니다. 등록 번호 " + rule.getId();
        }
        if (current.size() >= MAX_RULES) return "키워드는 최대 10개까지 등록할 수 있습니다. `$핫딜목록`에서 확인해 주세요.";
        var saved = rules.save(HotdealAlimEntity.builder()
                .target(member.getTarget()).keyword(keyword).sendYn("n").build());
        return "핫딜 알림 등록 완료 · 번호 " + saved.getId() + " · " + MattermostTable.text(keyword)
                + "\n해제하려면 `$핫딜해제 " + saved.getId() + "`";
    }

    @Transactional("crawlingTransactionManager")
    public String remove(MemberEnum member, String input) {
        if (!input.matches("[1-9][0-9]{0,18}")) throw new IllegalArgumentException("Invalid subscription ID");
        long id = Long.parseLong(input);
        lock(member);
        for (var rule : active(member)) {
            if (rule.getId() == id) {
                rule.updSendYn("y");
                return "핫딜 알림 " + id + "번을 해제했습니다.";
            }
        }
        return "내 알림에서 해당 번호를 찾을 수 없습니다. `$핫딜목록`에서 확인해 주세요.";
    }

    public String list(MemberEnum member, String input) {
        if (!input.isEmpty() && !member.getTarget().equals(input)) return SELF_ONLY;
        var current = active(member);
        if (current.isEmpty()) return "등록한 키워드가 없습니다. 예시 `$핫딜알림 SSD`";
        var table = new MattermostTable(MattermostTable.Column.right("등록 번호"), MattermostTable.Column.left("키워드"));
        for (var rule : current) table.row(rule.getId(), rule.getKeyword());
        return "**내 핫딜 알림** · " + current.size() + "/" + MAX_RULES + "개\n\n" + table.render()
                + "\n\n해제하려면 `$핫딜해제 등록번호`";
    }

    private List<HotdealAlimEntity> active(MemberEnum member) {
        return rules.findByTargetAndSendYn(member.getTarget(), "n").stream()
                .filter(rule -> member.getTarget().equals(rule.getTarget()))
                .sorted(Comparator.comparing(HotdealAlimEntity::getId)).toList();
    }

    private void lock(MemberEnum member) {
        // An empty subscription list has no row to lock. Serialize the first insert and the quota across workers.
        try {
            lock.holdUntilTransactionCompletes("service-batch:hotdeal-rule:" + member.getId());
        } catch (SQLException unavailable) {
            throw new CannotAcquireLockException("Could not lock hotdeal rules", unavailable);
        }
    }
}
