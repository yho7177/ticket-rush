package io.github.yho7177.ticketrush.settlement.settle;

/**
 * 정산 리포트 항목. 로그에는 label로, 지표에는 {@code settlement_report{item=이름}}으로 남는다.
 */
public enum ReportItem {

    MATCHED("정산 대상(MATCHED)", false),
    MISMATCH("대사 불일치", false),
    SALE("판매 줄", false),
    REFUND("환불 줄", false),
    /** 판매 자체가 대사 불일치라 정산하지 않았고, 그래서 뺄 것도 없다 */
    REFUND_SALE_EXCLUDED("판매가 불일치라 뺄 것이 없는 환불", false),

    SKIPPED("데이터 오류로 건너뛴 거래(batch_skip_log)", true),
    SALE_MISSING("이유 없이 빠진 판매", true),
    REFUND_MISSING("이유 없이 빠진 환불", true),
    /** 앞 날짜 정산이 끝나지 않았거나, 앞 날짜에 그 판매를 건너뛰었다(ADR 0027) */
    REFUND_WAITING_SALE("판매 줄이 없어 빠진 환불(앞 날짜 정산 확인)", true),
    REFUND_PG_ONLY("PG에만 있는 환불", true),
    REFUND_OURS_ONLY("우리에만 있는 환불", true),
    /** 줄을 쓴 뒤 PG 파일이 바뀌어 대사 결과가 달라졌다(ADR 0029) */
    STALE_LINE("정산 대상이 아닌데 남은 줄", true),
    OTHER_DATE("다른 날짜에 이미 정산된 줄", true),
    /** 확정·지급된 합계는 고치지 않으므로, 그 뒤 상세 줄이 바뀌면 어긋난다 */
    ORGANIZER_DIFF("합계가 상세 줄과 다른 기획사", true);

    private final String label;
    private final boolean needsCheck;

    ReportItem(String label, boolean needsCheck) {
        this.label = label;
        this.needsCheck = needsCheck;
    }

    public String label() {
        return label;
    }

    /** 0이 아니면 사람이 확인해야 한다 */
    public boolean needsCheck() {
        return needsCheck;
    }
}
