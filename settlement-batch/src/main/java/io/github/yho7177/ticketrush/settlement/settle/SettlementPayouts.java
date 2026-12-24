package io.github.yho7177.ticketrush.settlement.settle;

import java.time.LocalDate;

import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Isolation;
import org.springframework.transaction.annotation.Transactional;

/**
 * 하루 정산의 확정과 지급 표시(ADR 0033). 음수 지급액은 확정할 때 다음 정산으로 넘긴다.
 * 배치는 이월을 계산하지 않으므로 다시 돌려도 이월이 달라지지 않는다.
 */
@Service
public class SettlementPayouts {

    private final SettlementRepository settlements;

    public SettlementPayouts(SettlementRepository settlements) {
        this.settlements = settlements;
    }

    /**
     * 그날의 확정 전 행을 모두 확정한다. 한 트랜잭션이라 중간에 죽으면 하나도 확정되지 않는다.
     * <p>확정 전 행을 날짜와 상관없이 모두 잠가 확정을 한 번에 하나씩만 한다. 두 날짜를 동시에 확정해
     * 같은 음수를 두 번 빼는 것을 막는다. 잠금을 기다린 뒤 앞 확정의 결과를 봐야 하므로 READ_COMMITTED다
     * (REPEATABLE_READ는 기다리기 전 시점을 계속 읽을 수 있다).
     *
     * @return 이번에 확정한 기획사 수. 이미 확정된 날짜면 0
     */
    @Transactional(isolation = Isolation.READ_COMMITTED)
    public int confirm(LocalDate date) {
        LocalDate earliest = settlements.lockCalculated().stream().min(LocalDate::compareTo).orElse(null);
        if (earliest != null && earliest.isBefore(date)) {
            throw new NotPayableException("%s 정산을 먼저 확정해야 합니다(%s보다 이른 날짜가 확정되지 않았습니다)".formatted(earliest, date));
        }
        return settlements.confirm(date);
    }

    /**
     * 확정된 행 중 줄 돈이 있는 것에 지급 표시를 한다. 실제 송금은 하지 않는다.
     *
     * @return 이번에 표시한 기획사 수. 이미 표시한 날짜면 0
     */
    @Transactional
    public int markPaid(LocalDate date) {
        SettlementRepository.Totals totals = settlements.totals(date);
        if (totals.locked() < totals.organizers()) {
            throw new NotPayableException(date + " 정산이 확정되지 않았습니다");
        }
        return settlements.markPaid(date);
    }

    /** 확정·지급할 수 없는 상태. API는 409로 답한다 */
    public static final class NotPayableException extends RuntimeException {
        public NotPayableException(String message) {
            super(message);
        }
    }
}
