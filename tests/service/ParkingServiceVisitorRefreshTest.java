package service;

import database.AccountRepository;
import database.DatabaseException;
import model.ParkingRecord;
import model.ParkingSlot;
import model.Reservation;
import model.UserType;

import java.sql.SQLException;
import java.time.LocalDateTime;
import java.time.format.DateTimeFormatter;
import java.util.List;
import java.util.Locale;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.TimeUnit;
import java.util.concurrent.atomic.AtomicInteger;
import java.util.concurrent.atomic.AtomicReference;

public final class ParkingServiceVisitorRefreshTest {
    private static final String REQUESTER_ID = "visitor-refresh-test";
    private static final long THREAD_WAIT_MILLIS = 5_000;

    private ParkingServiceVisitorRefreshTest() { }

    public static void main(String[] args) throws Exception {
        testSnapshotReadFailurePreservesLiveState();
        testRefreshUsesDatabaseSnapshotInsteadOfCachedState();
        testConcurrentReaderSeesOnlyPublishedState();
        testConcurrentRefreshesCannotPublishOutOfOrder();
    }

    private static void testSnapshotReadFailurePreservesLiveState() throws Exception {
        ParkingService.ParkingState initialState = state("old", false);
        boolean[] reservationsWereLoaded = {false};
        ParkingService service = new ParkingService(() -> {
            List<Reservation> stagedReservations = snapshot("replacement", true).getReservations();
            require(stagedReservations.size() == 1, "The simulated reservation read did not complete.");
            reservationsWereLoaded[0] = true;
            throw new SQLException("Simulated failure while reading parking records.");
        }, initialState);

        try {
            service.refreshVisitorReservationState(REQUESTER_ID);
            throw new AssertionError("The simulated snapshot read failure was not propagated.");
        } catch (DatabaseException expected) {
            require(reservationsWereLoaded[0], "Failure occurred before reservations were staged.");
        }

        assertState(service.copyParkingState(), "old", false);
    }

    private static void testRefreshUsesDatabaseSnapshotInsteadOfCachedState() {
        ParkingService service = new ParkingService(() -> snapshot("fresh", true),
                state("cached", false));

        service.refreshVisitorReservationState(REQUESTER_ID);

        assertState(service.copyParkingState(), "fresh", true);
    }

    private static void testConcurrentReaderSeesOnlyPublishedState() throws Exception {
        CountDownLatch snapshotLoadStarted = new CountDownLatch(1);
        CountDownLatch allowSnapshotLoad = new CountDownLatch(1);
        CountDownLatch readerStarted = new CountDownLatch(1);
        AtomicReference<Throwable> failure = new AtomicReference<>();
        ParkingService service = new ParkingService(() -> {
            snapshotLoadStarted.countDown();
            await(allowSnapshotLoad);
            return snapshot("published", true);
        }, state("previous", false));

        AtomicReference<ParkingService.ParkingState> observedState = new AtomicReference<>();
        Thread refresher = new Thread(() -> runAndCapture(failure,
                () -> service.refreshVisitorReservationState(REQUESTER_ID)));
        Thread reader = new Thread(() -> runAndCapture(failure, () -> {
            readerStarted.countDown();
            observedState.set(service.copyParkingState());
        }));
        try {
            refresher.start();
            await(snapshotLoadStarted, "the refresh to begin loading its snapshot");
            reader.start();
            await(readerStarted, "the reader to attempt its service call");
            awaitBlocked(reader, "the reader");
            allowSnapshotLoad.countDown();

            joinThread(refresher);
            joinThread(reader);
            rethrowFailure(failure.get());
            assertState(observedState.get(), "published", true);
        } finally {
            snapshotLoadStarted.countDown();
            readerStarted.countDown();
            allowSnapshotLoad.countDown();
            try {
                joinThread(reader);
            } finally {
                joinThread(refresher);
            }
        }
    }

    private static void testConcurrentRefreshesCannotPublishOutOfOrder() throws Exception {
        CountDownLatch firstSnapshotLoadStarted = new CountDownLatch(1);
        CountDownLatch allowFirstSnapshotLoad = new CountDownLatch(1);
        CountDownLatch secondRefreshStarted = new CountDownLatch(1);
        AtomicInteger loadCount = new AtomicInteger();
        AtomicReference<Throwable> failure = new AtomicReference<>();
        ParkingService service = new ParkingService(() -> {
            if (loadCount.incrementAndGet() == 1) {
                firstSnapshotLoadStarted.countDown();
                await(allowFirstSnapshotLoad);
                return snapshot("older", true);
            }
            return snapshot("newer", true);
        }, state("initial", false));

        Thread firstRefresh = new Thread(() -> runAndCapture(failure,
                () -> service.refreshVisitorReservationState(REQUESTER_ID)));
        Thread secondRefresh = new Thread(() -> runAndCapture(failure, () -> {
            secondRefreshStarted.countDown();
            service.refreshVisitorReservationState(REQUESTER_ID);
        }));
        try {
            firstRefresh.start();
            await(firstSnapshotLoadStarted, "the first refresh to begin loading its snapshot");
            secondRefresh.start();
            await(secondRefreshStarted, "the second refresh to attempt its service call");
            awaitBlocked(secondRefresh, "the second refresh");
            allowFirstSnapshotLoad.countDown();

            joinThread(firstRefresh);
            joinThread(secondRefresh);
            rethrowFailure(failure.get());
            assertState(service.copyParkingState(), "newer", true);
        } finally {
            firstSnapshotLoadStarted.countDown();
            secondRefreshStarted.countDown();
            allowFirstSnapshotLoad.countDown();
            try {
                joinThread(secondRefresh);
            } finally {
                joinThread(firstRefresh);
            }
        }
    }

    private static ParkingService.ParkingState state(String marker, boolean active) {
        return ParkingService.buildParkingState(snapshot(marker, active));
    }

    private static AccountRepository.ParkingStateSnapshot snapshot(String marker, boolean active) {
        String requesterId = REQUESTER_ID + "-" + marker;
        String reservationId = "reservation-" + marker;
        String slotNumber = "V-" + marker.toUpperCase(Locale.ROOT);
        String start = LocalDateTime.now().plusHours(1)
                .format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm"));
        String end = LocalDateTime.now().plusHours(2)
                .format(DateTimeFormatter.ofPattern("uuuu-MM-dd HH:mm"));

        ParkingSlot slot = new ParkingSlot(slotNumber, "Standard-" + marker, "Visitor", active);
        slot.setActive(active);
        Reservation reservation = new Reservation(reservationId, requesterId, "Visitor",
                UserType.VISITOR, slotNumber, start, end, "Approved");
        ParkingRecord record = new ParkingRecord("record-" + marker, requesterId, requesterId,
                null, reservationId, slotNumber, null, LocalDateTime.now(), null, false,
                UserType.VISITOR);
        return new AccountRepository.ParkingStateSnapshot(
                List.of(slot), List.of(reservation), List.of(record));
    }

    private static void assertState(ParkingService.ParkingState state, String marker,
                                    boolean expectedSlotActive) {
        String requesterId = REQUESTER_ID + "-" + marker;
        String reservationId = "reservation-" + marker;
        String slotNumber = "V-" + marker.toUpperCase(Locale.ROOT);

        require(state.reservations.size() == 1
                        && reservationId.equals(state.reservations.get(0).getReservationId())
                        && requesterId.equals(state.reservations.get(0).getRequesterId()),
                "The refreshed reservation set was mixed or stale.");
        require(state.records.size() == 1
                        && ("record-" + marker).equals(state.records.get(0).getRecordId())
                        && reservationId.equals(state.records.get(0).getReservationId()),
                "The refreshed parking-record set was mixed or stale.");
        require(state.slots.size() == 1
                        && slotNumber.equals(state.slots.get(0).getSlotNumber())
                        && ("Standard-" + marker).equals(state.slots.get(0).getSlotType())
                        && state.slots.get(0).isActive() == expectedSlotActive
                        && !state.slots.get(0).checkAvailability()
                        && requesterId.equals(state.slots.get(0).getAssignedVisitorId())
                        && reservationId.equals(state.slots.get(0).getAssignedReservationId()),
                "The refreshed parking-slot set was mixed or stale.");
    }

    private static void await(CountDownLatch latch, String description) throws InterruptedException {
        require(latch.await(THREAD_WAIT_MILLIS, TimeUnit.MILLISECONDS),
                "Timed out waiting for " + description + ".");
    }

    private static void awaitBlocked(Thread thread, String description) throws InterruptedException {
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(THREAD_WAIT_MILLIS);
        while (System.nanoTime() < deadline) {
            if (thread.getState() == Thread.State.BLOCKED) return;
            require(thread.isAlive(), description + " terminated before blocking on the service monitor.");
            Thread.sleep(1);
        }
        throw new AssertionError("Timed out waiting for " + description + " to block on the service monitor.");
    }

    private static void joinThread(Thread thread) {
        if (thread == null) return;
        boolean interrupted = false;
        long deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(THREAD_WAIT_MILLIS);
        while (thread.isAlive() && System.nanoTime() < deadline) {
            try {
                thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
            } catch (InterruptedException ex) {
                interrupted = true;
            }
        }
        if (thread.isAlive()) {
            thread.interrupt();
            deadline = System.nanoTime() + TimeUnit.MILLISECONDS.toNanos(THREAD_WAIT_MILLIS);
            while (thread.isAlive() && System.nanoTime() < deadline) {
                try {
                    thread.join(Math.max(1, TimeUnit.NANOSECONDS.toMillis(deadline - System.nanoTime())));
                } catch (InterruptedException ex) {
                    interrupted = true;
                }
            }
        }
        if (interrupted) Thread.currentThread().interrupt();
        require(!thread.isAlive(), "A refresh test thread did not terminate.");
    }

    private static void await(CountDownLatch latch) throws SQLException {
        try {
            latch.await();
        } catch (InterruptedException ex) {
            Thread.currentThread().interrupt();
            throw new SQLException("Interrupted while simulating a parking-state read.", ex);
        }
    }

    private static void runAndCapture(AtomicReference<Throwable> failure, Runnable action) {
        try {
            action.run();
        } catch (Throwable ex) {
            failure.compareAndSet(null, ex);
        }
    }

    private static void rethrowFailure(Throwable failure) throws Exception {
        if (failure == null) return;
        if (failure instanceof Exception) throw (Exception) failure;
        if (failure instanceof Error) throw (Error) failure;
        throw new AssertionError(failure);
    }

    private static void require(boolean condition, String message) {
        if (!condition) throw new AssertionError(message);
    }
}
