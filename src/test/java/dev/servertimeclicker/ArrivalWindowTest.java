package dev.servertimeclicker;

import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Random;

import static org.junit.jupiter.api.Assertions.assertTrue;

/** 지키는 규칙은 하나다: lower를 믿고 눌러도 요청이 목표 시각 전에 도착하지 않는다. */
class ArrivalWindowTest {
    private static final long BASE = 1_700_000_000_000L;

    /** 서버 시계 오차 offset, 편도 up/down인 회선에서 sent에 보낸 요청. */
    private static ArrivalWindow.Probe probe(long sent, long offset, long up, long down) {
        long serverMillis = Math.floorDiv(sent + up + offset, 1000) * 1000;
        return new ArrivalWindow.Probe(serverMillis, sent, sent + up + down);
    }

    @Test
    void 왕복이_비대칭이고_흔들려도_참값이_구간_안에_있다() {
        Random random = new Random(1);
        for (int round = 0; round < 2000; round++) {
            long offset = random.nextLong(-3000, 3000);
            long minUp = random.nextLong(1, 100);
            long minDown = random.nextLong(1, 100);
            List<ArrivalWindow.Probe> probes = new ArrayList<>();
            probes.add(probe(BASE, offset, minUp, minDown));
            long sent = BASE;
            for (int i = 0; i < 40; i++) {
                sent += random.nextLong(5, 200);
                probes.add(probe(sent, offset, minUp + random.nextLong(80), minDown + random.nextLong(80)));
            }

            ArrivalWindow window = ArrivalWindow.from(probes);
            long truth = offset + minUp;
            assertTrue(window.lower() <= truth && truth < window.upper(),
                    "참값 %d, 구간 %s".formatted(truth, window));
        }
    }

    @Test
    void 시계가_다른_서버가_섞이면_느린_서버보다_먼저_도착하지_않는다() {
        long slowOffset = 0;
        long fastOffset = 60;
        List<ArrivalWindow.Probe> probes = new ArrayList<>();
        for (int i = 0; i < 200; i++) {
            probes.add(probe(BASE + i * 10, i % 2 == 0 ? slowOffset : fastOffset, 5, 5));
        }

        ArrivalWindow window = ArrivalWindow.from(probes);
        assertTrue(window.lower() <= slowOffset + 5, window.toString());
    }

    @Test
    void 초_경계를_못_봤으면_일찍_누르지_않고_구간이_넓게_남는다() {
        List<ArrivalWindow.Probe> probes = List.of(
                probe(BASE + 700, 0, 10, 10), probe(BASE + 720, 0, 10, 10));

        ArrivalWindow window = ArrivalWindow.from(probes);
        assertTrue(window.lower() <= 10 && window.width() > 900, window.toString());
    }
}
