package io.github.yho7177.ticketrush.settlement.generate;

import java.math.BigDecimal;
import java.time.Duration;
import java.time.LocalDate;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.format.DateTimeFormatter;
import java.util.Random;

import io.github.yho7177.ticketrush.domain.payment.PaymentStatus;
import io.github.yho7177.ticketrush.domain.reservation.ReservationStatus;

/**
 * 시드 하나로 정해지는 하루치 데이터. 모든 행은 (시드, 테이블, id)만으로 계산되는 순수 함수다.
 * <p>
 * 행마다 {@code new Random(mix(seed, 테이블, id))}를 만든다. 난수 하나를 처음부터 이어 쓰면
 * 앞 행을 다 만들어야 뒤 행을 알 수 있지만, 이 방식은 어느 행이든 따로 계산된다.
 * 그래서 청크 중간에 실패해 재시작해도, 예매·결제·환불 Step이 서로 다른 시점에 같은 행을 다시 계산해도 값이 같다.
 *
 * @param date  거래 날짜 (예매·결제 승인이 모두 이 날 안에 있다)
 * @param seed  시드
 * @param count 예매 = 결제 건수
 */
public record GenerationPlan(LocalDate date, long seed, long count, int organizers, int events, int members) {

    public static final String[] GRADE_NAMES = {"VIP", "R", "S"};
    /** 등급별 예매 비율 VIP 20%, R 30%, S 50% */
    private static final double[] GRADE_SHARE = {0.2, 0.3, 0.5};
    /** 등급별 가격 범위(원, 1,000원 단위) */
    private static final long[][] GRADE_PRICE = {{150_000, 220_000}, {100_000, 149_000}, {50_000, 99_000}};
    /** 이 수의 기획사(앞 번호)가 공연의 절반을 가져간다 */
    static final double HOT_ORGANIZER_RATIO = 0.05;
    static final double HOT_EVENT_SHARE = 0.5;
    static final double REFUND_RATE = 0.03;
    /** 환불 중 정산 날짜 뒤(1~3일 뒤)에 들어오는 비율 */
    static final double LATE_REFUND_RATE = 0.2;
    /** 예매는 하루 마지막 10분에는 만들지 않는다. 결제 승인(최대 2분 뒤)이 다음 날로 넘어가지 않게 */
    private static final int RESERVATION_WINDOW_SECONDS = 86_400 - 600;

    // 테이블마다 다른 난수열을 쓰게 하는 값
    private static final long ORGANIZER = 1, EVENT = 2, GRADE = 3, MEMBER = 4, RESERVATION = 5, REFUND = 6;

    private static final DateTimeFormatter COMPACT = DateTimeFormatter.BASIC_ISO_DATE;

    public static GenerationPlan of(LocalDate date, long seed, long count, GenerationProperties sizes) {
        return new GenerationPlan(date, seed, count, sizes.organizers(), sizes.events(), sizes.members());
    }

    public GenerationPlan {
        if (count < 1 || organizers < 1 || events < 1 || members < 1) {
            throw new IllegalArgumentException("건수와 규모는 1 이상이어야 합니다");
        }
        // 한 공연 안에서 회원이 겹치지 않으려면 공연당 예매 수가 회원 수보다 작아야 한다
        if ((count + events - 1) / events > members) {
            throw new IllegalArgumentException("공연당 예매 수가 회원 수보다 많습니다");
        }
        if (members % 7919 == 0) {
            throw new IllegalArgumentException("회원 수는 7919의 배수일 수 없습니다");
        }
    }

    public long gradeCount() {
        return (long) events * GRADE_NAMES.length;
    }

    // ---------------------------------------------------------------- 행

    public record Organizer(long id, String name, BigDecimal platformFeeRate, LocalDateTime createdAt) {
    }

    public record Event(long id, long organizerId, String title, String venue, LocalDateTime startsAt,
                        LocalDateTime saleStartsAt, LocalDateTime saleEndsAt) {
    }

    public record Grade(long id, long eventId, String name, long price, int totalQuantity) {
    }

    public record Member(long id, String email, String name, LocalDateTime createdAt) {
    }

    /** 예매·결제·환불을 한 번에 계산한 결과. 세 Step이 같은 id로 각자 다시 계산한다. */
    public record Sale(long id, long eventId, long gradeId, long memberId, int quantity, long amount,
                       LocalDateTime reservedAt, LocalDateTime approvedAt, LocalDateTime refundedAt,
                       String pgTxId, String refundTxId) {

        public boolean refunded() {
            return refundedAt != null;
        }

        public ReservationStatus reservationStatus() {
            return refunded() ? ReservationStatus.CANCELLED : ReservationStatus.CONFIRMED;
        }

        public PaymentStatus paymentStatus() {
            return refunded() ? PaymentStatus.CANCELLED : PaymentStatus.APPROVED;
        }
    }

    public Organizer organizer(long id) {
        Random r = rng(ORGANIZER, id);
        // 5.00% ~ 15.00%, 0.01%p 단위
        BigDecimal rate = BigDecimal.valueOf(500 + r.nextInt(1001), 4);
        return new Organizer(id, "기획사-%04d".formatted(id), rate, dayStart().minusDays(365 + r.nextInt(365)));
    }

    /** 기획사 앞 5%가 공연의 절반을 가져간다(일부 기획사에 매출이 몰린다) */
    public Event event(long id) {
        Random r = rng(EVENT, id);
        int hot = Math.max(1, (int) (organizers * HOT_ORGANIZER_RATIO));
        long organizerId = r.nextDouble() < HOT_EVENT_SHARE ? 1 + r.nextInt(hot) : 1 + r.nextInt(organizers);
        LocalDateTime startsAt = date.plusDays(7 + r.nextInt(84)).atTime(19, 0);
        LocalDateTime saleStartsAt = date.minusDays(1 + r.nextInt(30)).atTime(10, 0);
        return new Event(id, organizerId, "공연-%05d".formatted(id), "공연장-%02d".formatted(1 + r.nextInt(50)),
                startsAt, saleStartsAt, startsAt.minusDays(1));
    }

    /** 등급 id = (공연 id − 1) × 3 + (VIP 1, R 2, S 3) */
    public Grade grade(long id) {
        Random r = rng(GRADE, id);
        int g = (int) ((id - 1) % GRADE_NAMES.length);
        long[] range = GRADE_PRICE[g];
        long price = range[0] + 1_000L * r.nextInt((int) ((range[1] - range[0]) / 1_000) + 1);
        // 예상 판매량(공연당 예매 × 등급 비율 × 평균 1.3장)의 2배를 재고로 둔다. 남은 수량은 마지막 Step이 맞춘다
        long perEvent = (count + events - 1) / events;
        int total = (int) Math.max(100, Math.ceil(perEvent * GRADE_SHARE[g] * 1.3 * 2));
        return new Grade(id, (id - 1) / GRADE_NAMES.length + 1, GRADE_NAMES[g], price, total);
    }

    /** 이메일은 순번: member0000001@ticket-rush.test */
    public Member member(long id) {
        Random r = rng(MEMBER, id);
        return new Member(id, "member%07d@ticket-rush.test".formatted(id), "회원%07d".formatted(id),
                dayStart().minusDays(1 + r.nextInt(730)).plusSeconds(r.nextInt(86_400)));
    }

    /**
     * 예매 id로 예매·결제·환불을 정한다.
     * <ul>
     *   <li>공연 = id를 공연 수로 나눈 나머지(공연마다 고르게), 공연 안 순번 k = 몫</li>
     *   <li>회원 = (k × 7919 + 공연 × 104729) mod 회원 수. 7919는 회원 수(10^6)와 서로소라 한 공연 안에서 회원이 겹치지 않는다</li>
     *   <li>예매 시각은 그날 00:00~23:50 균등, 승인은 3~120초 뒤</li>
     *   <li>환불 3%, 그중 20%는 1~3일 뒤(정산 날짜 뒤), 나머지는 승인 뒤 같은 날</li>
     * </ul>
     */
    public Sale sale(long id) {
        long eventId = (id - 1) % events + 1;
        long k = (id - 1) / events;
        long memberId = Math.floorMod(k * 7919L + eventId * 104_729L, (long) members) + 1;

        Random r = rng(RESERVATION, id);
        double u = r.nextDouble();
        int g = u < GRADE_SHARE[0] ? 0 : u < GRADE_SHARE[0] + GRADE_SHARE[1] ? 1 : 2;
        long gradeId = (eventId - 1) * GRADE_NAMES.length + g + 1;
        int quantity = r.nextDouble() < 0.7 ? 1 : 2;
        long amount = grade(gradeId).price() * quantity;
        LocalDateTime reservedAt = dayStart().plusSeconds(r.nextInt(RESERVATION_WINDOW_SECONDS)).plusNanos(r.nextInt(1000) * 1_000_000L);
        LocalDateTime approvedAt = reservedAt.plusSeconds(3 + r.nextInt(118)).plusNanos(r.nextInt(1000) * 1_000_000L);

        Random rr = rng(REFUND, id);
        LocalDateTime refundedAt = null;
        if (rr.nextDouble() < REFUND_RATE) {
            if (rr.nextDouble() < LATE_REFUND_RATE) {
                refundedAt = date.plusDays(1 + rr.nextInt(3)).atStartOfDay().plusSeconds(rr.nextInt(86_400));
            } else {
                // 승인 1초 뒤 ~ 자정 전. 승인은 늦어도 23:52라 남은 시간이 8분 이상이다
                long untilMidnight = Duration.between(approvedAt, dayStart().plusDays(1)).toSeconds();
                refundedAt = approvedAt.plusSeconds(1 + rr.nextLong(untilMidnight - 1));
            }
        }
        return new Sale(id, eventId, gradeId, memberId, quantity, amount, reservedAt, approvedAt, refundedAt,
                pgTxId(id), refundedAt == null ? null : refundTxId(id));
    }

    public String pgTxId(long paymentId) {
        return "pg_%s_%09d".formatted(date.format(COMPACT), paymentId);
    }

    public String refundTxId(long paymentId) {
        return "pgc_%s_%09d".formatted(date.format(COMPACT), paymentId);
    }

    public LocalDateTime dayStart() {
        return date.atTime(LocalTime.MIDNIGHT);
    }

    private Random rng(long table, long id) {
        return new Random(mix(seed, table, id));
    }

    /** SplitMix64 마무리 함수로 (시드, 테이블, id)를 섞는다. 이웃한 id끼리 난수열이 닮지 않게 */
    static long mix(long seed, long table, long id) {
        long z = seed * 0x9E3779B97F4A7C15L + table * 0xD1B54A32D192ED03L + id;
        z = (z ^ (z >>> 30)) * 0xBF58476D1CE4E5B9L;
        z = (z ^ (z >>> 27)) * 0x94D049BB133111EBL;
        return z ^ (z >>> 31);
    }
}
