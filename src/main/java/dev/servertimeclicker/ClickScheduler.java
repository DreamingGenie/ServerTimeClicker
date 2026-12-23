package dev.servertimeclicker;

import java.awt.Robot;
import java.awt.event.InputEvent;
import java.time.Instant;
import java.time.LocalDateTime;
import java.time.LocalTime;
import java.time.ZoneId;
import java.time.ZonedDateTime;
import java.util.List;
import java.util.concurrent.ExecutionException;
import java.util.concurrent.FutureTask;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.TimeoutException;

public class ClickScheduler {
    public static final long DEFAULT_INTERVAL_MILLIS = 300;
    public static final long MIN_INTERVAL_MILLIS = 20;
    public static final long MAX_INTERVAL_MILLIS = 10000;

    /** 목표까지 최소한 이만큼은 남아 있어야 한다. 목표 7초 전 정밀 동기화를 위한 여유. */
    public static final long MIN_LEAD_MILLIS = 10_000;

    private static final ZoneId KST = ZoneId.of("Asia/Seoul");
    /** 도착 구간의 가장 늦은 쪽에 더하는 여유. 시각을 밀리초로 내림해 재는 오차를 덮는다. */
    private static final long ROUNDING_MARGIN_MILLIS = 3;
    private static final long FINAL_MOUSE_MOVE_LEAD_MILLIS = 20;
    // press~release 사이 유지 시간. 대상 앱이 클릭을 확실히 인식하도록 최소한의 지연을 준다
    // (즉시 press+release하면 초고속 이벤트를 앱이 놓쳐 클릭이 씹히는 경우가 있다).
    private static final long CLICK_HOLD_MILLIS = 10;
    /** 정밀 동기화를 시작하는 시점(목표까지 남은 시간). */
    private static final long PRECISE_SYNC_LEAD_MILLIS = 7000;
    /** 정밀 동기화를 기다려 줄 상한. 넘기면 직전 offset으로 간다. */
    private static final long PRECISE_SYNC_DEADLINE_MILLIS = ServerTimeSync.PRECISE_BUDGET_MILLIS + 1000;

    private final ServerTimeSync timeSync;

    public ClickScheduler(ServerTimeSync timeSync) {
        this.timeSync = timeSync;
    }

    /**
     * 목표 시각에 첫 좌표를 클릭하고, 이후 좌표를 순서대로 intervalMillis 간격으로 클릭한다.
     * 각 클릭 시각은 직전 클릭이 아니라 목표 시각을 기준으로 계산하므로 오차가 누적되지 않는다.
     *
     * @return 첫 클릭의 오차와 정밀 동기화 성공 여부
     */
    public ClickResult scheduleClicksAt(List<Point> points, long targetMillis, long intervalMillis,
            ProgressListener listener) throws Exception {
        if (points == null || points.isEmpty()) {
            throw new IllegalArgumentException("클릭할 좌표가 없습니다.");
        }

        ProgressListener progress = listener != null ? listener : (stage, index) -> { };

        long interval = Math.clamp(intervalMillis, MIN_INTERVAL_MILLIS, MAX_INTERVAL_MILLIS);
        LocalDateTime targetTime = LocalDateTime.ofInstant(Instant.ofEpochMilli(targetMillis), KST);
        System.out.printf("예약 기준 시각: %02d:%02d:%02d.000 | 좌표 %d개 | 간격 %d ms%n",
                targetTime.getHour(), targetTime.getMinute(), targetTime.getSecond(),
                points.size(), interval);

        progress.onStage(Stage.WAITING, 0);
        waitUntilRough(targetMillis - PRECISE_SYNC_LEAD_MILLIS);
        // 정밀 동기화부터 클릭까지, 주기 동기화가 offset을 덜 정밀한 값으로 덮어쓰지 못하게 막는다.
        timeSync.setBackgroundSyncPaused(true);
        try {
            progress.onStage(Stage.SYNCING, 0);
            boolean precisionSyncFailed = !syncPreciseOrKeepOffset();
            progress.onStage(precisionSyncFailed ? Stage.ARMED_WITHOUT_SYNC : Stage.ARMED, 0);
            long safeDelayMillis = getSafeDelayMillis();
            long firstClickMillis = targetMillis + safeDelayMillis;
            System.out.printf("실제 클릭 목표: 예약 기준 +%d ms%n", safeDelayMillis);

            Robot robot = new Robot();
            robot.setAutoDelay(0);

            Point first = points.get(0);
            robot.mouseMove(first.x(), first.y());
            timeSync.waitUntilServerTime(firstClickMillis - FINAL_MOUSE_MOVE_LEAD_MILLIS);
            robot.mouseMove(first.x(), first.y());

            long firstDelta = 0;
            for (int i = 0; i < points.size(); i++) {
                Point point = points.get(i);
                long clickMillis = firstClickMillis + i * interval;

                if (i > 0) {
                    // 다음 좌표로 미리 이동해 두고 클릭 시각을 기다린다.
                    timeSync.waitUntilServerTime(clickMillis - FINAL_MOUSE_MOVE_LEAD_MILLIS);
                    robot.mouseMove(point.x(), point.y());
                }

                timeSync.waitUntilServerTime(clickMillis);
                // 누르는 순간을 잰다. 떼고 나서 재면 누르고 있던 시간이 오차에 섞인다.
                long delta = timeSync.getServerTimeMillis() - targetMillis;
                robot.mousePress(InputEvent.BUTTON1_DOWN_MASK);
                try {
                    if (CLICK_HOLD_MILLIS > 0) {
                        Thread.sleep(CLICK_HOLD_MILLIS);
                    }
                } finally {
                    // hold 중 취소로 인터럽트가 걸려도 버튼을 놓고 나간다.
                    // 놓지 않으면 마우스 왼쪽 버튼이 눌린 채로 시스템에 남는다.
                    robot.mouseRelease(InputEvent.BUTTON1_DOWN_MASK);
                }

                progress.onStage(Stage.CLICKED, i + 1);

                System.out.printf("클릭 %d/%d 완료 (%d, %d). 목표 대비 %+d ms%n",
                        i + 1, points.size(), point.x(), point.y(), delta);
                if (i == 0) {
                    firstDelta = delta;
                }
            }

            return new ClickResult(firstDelta, precisionSyncFailed);
        } finally {
            timeSync.setBackgroundSyncPaused(false);
        }
    }

    /**
     * 목표 직전 정밀 동기화. 실패해도 예약을 포기하지 않는다. 직전까지 쓰던 offset은
     * 대개 30여 초 안에 잰 값이고 그만큼 오차 구간도 넓혀 쓰므로 그대로 클릭해도 된다.
     * 여기서 예외를 올리면 한 번뿐인 예약이 복구 가능한 네트워크 오류 하나로 통째로 날아간다. 하필 이 순간이 대상
     * 사이트가 가장 붐비는 때라 실패 확률도 평소보다 높다. 취소는 그대로 올린다.
     *
     * @return 정밀 동기화에 성공했으면 true
     */
    private boolean syncPreciseOrKeepOffset() throws InterruptedException {
        // 별도 스레드에 맡기고 여기서 기다린다. 소켓 읽기는 인터럽트에 반응하지 않아
        // 같은 스레드에서 부르면 취소가 연결 타임아웃만큼 늦고, 그사이 마우스가 첫 좌표로
        // 움직이기까지 한다. 또 목표까지 7초뿐이라 동기화가 길어지면 클릭이 늦으므로,
        // 기다림에 상한을 두고 넘기면 직전 offset으로 간다.
        long deadlineMillis = System.currentTimeMillis() + ServerTimeSync.PRECISE_BUDGET_MILLIS;
        FutureTask<Void> task = new FutureTask<>(() -> {
            timeSync.syncPrecise(deadlineMillis);
            return null;
        });
        Thread worker = new Thread(task, "precise-sync");
        worker.setDaemon(true);
        worker.start();

        try {
            task.get(PRECISE_SYNC_DEADLINE_MILLIS, TimeUnit.MILLISECONDS);
            return true;
        } catch (InterruptedException e) {
            task.cancel(true);
            throw e;
        } catch (TimeoutException e) {
            task.cancel(true);
            System.out.println("정밀 동기화 시간 초과, 직전 offset으로 진행");
            return false;
        } catch (ExecutionException e) {
            System.out.println("정밀 동기화 실패, 직전 offset으로 진행: " + e.getCause().getMessage());
            return false;
        }
    }

    /**
     * 목표 시각(표시 중인 서버 시계 기준)에서 첫 클릭까지의 지연. 측정 오차 구간의 어디가
     * 참이든 요청이 목표 전에 도착하지 않는 가장 이른 시각이다. 네트워크 지연을 믿고 목표
     * 전에 누르지는 않는다. 목표가 되어야 버튼이 눌리는 페이지에서는 그 클릭이 통째로
     * 버려지기 때문이다.
     */
    public long getSafeDelayMillis() {
        return Math.max(0, timeSync.getArrivalRiskMillis() + ROUNDING_MARGIN_MILLIS);
    }

    public long calcNextTargetMillis() {
        long now = timeSync.getServerTimeMillis();
        long secondsInHour = (now / 1000) % 3600;
        long secondsTo30 = 1800 - (secondsInHour % 1800);

        if (secondsTo30 * 1000 <= MIN_LEAD_MILLIS) {
            secondsTo30 += 1800;
        }

        return (now / 1000 + secondsTo30) * 1000L;
    }

    /**
     * 입력한 시각을 절대 시각으로 바꾼다. 이미 지난 시각은 다음 날로 본다(HH:mm:ss만
     * 받으므로 그 해석뿐이다).
     *
     * @throws IllegalArgumentException 목표가 지금부터 MIN_LEAD_MILLIS 안쪽일 때.
     *         조용히 다음 날로 미루면 사용자가 노린 순간을 통째로 놓친다.
     */
    public long calcTargetMillis(LocalTime targetTime) {
        long nowMillis = timeSync.getServerTimeMillis();
        ZonedDateTime now = Instant.ofEpochMilli(nowMillis).atZone(KST);
        ZonedDateTime target = now.toLocalDate().atTime(targetTime).atZone(KST);

        if (target.isBefore(now)) {
            target = target.plusDays(1);
        }

        long targetMillis = target.toInstant().toEpochMilli();
        if (targetMillis - nowMillis < MIN_LEAD_MILLIS) {
            throw new IllegalArgumentException(
                    "목표 시각까지 %d초도 남지 않았습니다. 목표 %d초 전 정밀 동기화가 필요하니 더 뒤로 잡으세요."
                            .formatted(MIN_LEAD_MILLIS / 1000, PRECISE_SYNC_LEAD_MILLIS / 1000));
        }
        return targetMillis;
    }

    private void waitUntilRough(long targetMillis) throws InterruptedException {
        while (true) {
            ServerTimeSync.throwIfInterrupted();
            long remaining = targetMillis - timeSync.getServerTimeMillis();
            if (remaining <= 0) {
                return;
            }
            Thread.sleep(Math.min(remaining, 100));
        }
    }

    /**
     * 예약이 지금 어느 단계인지. 화면은 카운트다운 숫자만으로는 목표 직전에 무슨 일이
     * 벌어지는지 알 수 없어, 스케줄러가 단계를 알린다. 문구는 이 enum을 받는 쪽이 정한다.
     */
    public enum Stage {
        /** 목표 7초 전까지 대기 */
        WAITING,
        /** 목표 직전 정밀 동기화 중 */
        SYNCING,
        /** 정밀 동기화를 마치고 클릭 시각 대기 */
        ARMED,
        /** 정밀 동기화에 실패해 직전 기준으로 클릭 시각 대기 */
        ARMED_WITHOUT_SYNC,
        /** 클릭 한 번을 마침 */
        CLICKED
    }

    /** 단계 보고. 예약 스레드에서 불리므로 받는 쪽이 UI 스레드로 넘겨야 한다. */
    @FunctionalInterface
    public interface ProgressListener {
        /** clickIndex는 CLICKED일 때 1부터, 그 외에는 0. */
        void onStage(Stage stage, int clickIndex);
    }

    /**
     * 클릭 결과. 오차만으로는 "정밀 동기화를 못 한 채 이전 기준으로 눌렀다"는 사실을
     * 화면에 전할 수 없어 함께 돌려준다.
     */
    public record ClickResult(long firstDeltaMillis, boolean precisionSyncFailed) {
    }
}
