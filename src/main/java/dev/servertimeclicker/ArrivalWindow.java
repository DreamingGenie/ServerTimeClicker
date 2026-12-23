package dev.servertimeclicker;

import java.util.List;

/**
 * 지금 보낸 요청이 서버에 닿는 순간의 서버 시각을 "내 PC 시각 + x"로 적을 때, x가 들어 있는
 * 구간 [lower, upper). x는 서버 시계 오차에 가장 빠른 편도 지연을 더한 값이다.
 *
 * <p>Date 헤더는 초 단위지만 응답 하나하나가 x의 범위를 확정한다. 내 시각 b에 보낸 요청에
 * 서버가 s초라고 답했다면 s <= b + x_i < s + 1초다(x_i는 그 요청의 값). 왕복이 최솟값보다
 * 길었던 만큼은 올라가는 길에서 늦었을 수 있으므로 하한에서 뺀다. 이렇게 얻은 범위를 전부
 * 겹치면 왕복이 대칭이라는 가정 없이 구간이 남는다.
 *
 * <p>{@code 목표 - lower}에 누르면 구간 안 어디가 참이든 목표보다 먼저 도착하지 않는다.
 */
record ArrivalWindow(long lower, long upper, long minRoundTripMillis) {

    /** 요청 한 건. serverMillis는 Date 헤더 값(초 단위로 내림된 서버 시각)이다. */
    record Probe(long serverMillis, long sentMillis, long receivedMillis) {
        long roundTripMillis() {
            return receivedMillis - sentMillis;
        }
    }

    static ArrivalWindow from(List<Probe> probes) {
        long minRtt = probes.stream().mapToLong(Probe::roundTripMillis).min().orElseThrow();

        long upper = Long.MAX_VALUE;
        for (Probe probe : probes) {
            upper = Math.min(upper, probe.serverMillis() + 1000 - probe.sentMillis());
        }

        long lower = Long.MIN_VALUE;
        long highest = Long.MIN_VALUE;
        for (Probe probe : probes) {
            long excess = probe.roundTripMillis() - minRtt;
            long bound = probe.serverMillis() - probe.sentMillis() - excess;
            highest = Math.max(highest, bound);
            if (bound < upper) {
                lower = Math.max(lower, bound);
            }
        }

        // 하한이 상한을 넘으면 시계가 서로 다른 서버들이 번갈아 답한 것이다. 클릭이 어느
        // 서버로 갈지 모르므로 가장 느린 서버(upper)를 기준으로 어긋난 만큼 더 물러선다.
        if (highest >= upper) {
            lower = Math.min(lower, upper - 1 - (highest - upper));
        }
        return new ArrivalWindow(lower, upper, minRtt);
    }

    long width() {
        return upper - lower;
    }

    long middle() {
        return Math.floorDiv(lower + upper, 2);
    }

    /** 서버 시계 오차의 추정값. 편도 지연을 왕복의 절반으로 보므로 구간과 달리 보장은 없다. */
    long clockOffset() {
        return middle() - minRoundTripMillis / 2;
    }

    /** 잰 지 오래된 구간을 PC와 서버 시계가 그동안 벌어졌을 만큼 넓힌다. */
    ArrivalWindow widenedBy(long driftMillis) {
        return new ArrivalWindow(lower - driftMillis, upper + driftMillis, minRoundTripMillis);
    }
}
