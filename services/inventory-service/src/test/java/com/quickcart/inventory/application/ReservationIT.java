package com.quickcart.inventory.application;

import static com.quickcart.inventory.TestInfrastructure.GACHIBOWLI;
import static com.quickcart.inventory.TestInfrastructure.KONDAPUR;
import static com.quickcart.inventory.TestInfrastructure.MADHAPUR;
import static org.assertj.core.api.Assertions.assertThat;

import java.util.ArrayList;
import java.util.List;
import java.util.UUID;
import java.util.concurrent.Callable;
import java.util.concurrent.CountDownLatch;
import java.util.concurrent.ExecutorService;
import java.util.concurrent.Executors;
import java.util.concurrent.Future;
import java.util.concurrent.TimeUnit;
import java.util.stream.IntStream;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.context.annotation.Import;
import org.springframework.dao.DuplicateKeyException;
import org.springframework.jdbc.core.JdbcTemplate;

import com.quickcart.contracts.CommitStock;
import com.quickcart.contracts.ConfirmReservation;
import com.quickcart.contracts.EnvelopeFactory;
import com.quickcart.contracts.EventEnvelope;
import com.quickcart.contracts.LineItem;
import com.quickcart.contracts.ReleaseStock;
import com.quickcart.contracts.ReservationConfirmed;
import com.quickcart.contracts.ReservationExpired;
import com.quickcart.contracts.ReserveStock;
import com.quickcart.contracts.StockCommitted;
import com.quickcart.contracts.StockReleased;
import com.quickcart.contracts.StockReservationFailed;
import com.quickcart.contracts.StockReserved;
import com.quickcart.inventory.TestInfrastructure;
import com.quickcart.messaging.MessagingJson;

@SpringBootTest
@Import(TestInfrastructure.class)
class ReservationIT {

    @Autowired
    ReservationService reservations;
    @Autowired
    ReservationExpiryJob expiryJob;
    @Autowired
    EnvelopeFactory envelopes;
    @Autowired
    JdbcTemplate jdbc;

    @Test
    void reserve_200ConcurrentOrdersForStockOf100_exactly100Succeed_noNegativeStock() throws Exception {
        List<UUID> orders = IntStream.range(0, 200).mapToObj(i -> UUID.randomUUID()).toList();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(50);
        try {
            List<Future<?>> results = new ArrayList<>();
            for (UUID order : orders) {
                results.add(pool.submit(() -> {
                    start.await();
                    reserve(order, KONDAPUR, List.of(new LineItem("FLASH-001", 1)));
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> result : results) {
                result.get(2, TimeUnit.MINUTES);
            }
        } finally {
            pool.shutdownNow();
        }

        List<Record> replies = orders.stream().map(this::lastReply).toList();
        assertThat(replies).filteredOn(StockReserved.class::isInstance).hasSize(100);
        assertThat(replies).filteredOn(StockReservationFailed.class::isInstance).hasSize(100)
                .allSatisfy(reply -> assertThat((StockReservationFailed) reply)
                        .returns("OUT_OF_STOCK", StockReservationFailed::reason)
                        .returns(List.of("FLASH-001"), StockReservationFailed::unavailableSkus));
        assertThat(stock(KONDAPUR, "FLASH-001")).containsExactly(100, 100);   // on_hand, reserved
        assertThat(jdbc.queryForObject("select count(*) from reservation where order_id = any(?::uuid[])", Integer.class,
                (Object) orders.stream().map(UUID::toString).toArray(String[]::new))).isEqualTo(100);
    }

    @Test
    void multiItemOrdersInOppositeSkuOrder_runConcurrentlyWithoutDeadlock() throws Exception {
        jdbc.update("update store_product set on_hand = 1000, reserved = 0 where store_id = ? and sku in ('DAIRY-002', 'DAIRY-003')", GACHIBOWLI);
        List<UUID> orders = IntStream.range(0, 60).mapToObj(i -> UUID.randomUUID()).toList();
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(30);
        try {
            List<Future<?>> results = new ArrayList<>();
            for (int i = 0; i < orders.size(); i++) {
                UUID order = orders.get(i);
                List<LineItem> items = i % 2 == 0
                        ? List.of(new LineItem("DAIRY-002", 1), new LineItem("DAIRY-003", 1))
                        : List.of(new LineItem("DAIRY-003", 1), new LineItem("DAIRY-002", 1));
                results.add(pool.submit((Callable<Void>) () -> {
                    start.await();
                    reserve(order, GACHIBOWLI, items);
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> result : results) {
                result.get(2, TimeUnit.MINUTES);   // a deadlock would surface here as an exception
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(orders.stream().map(this::lastReply)).allMatch(StockReserved.class::isInstance);
        assertThat(stock(GACHIBOWLI, "DAIRY-002")).containsExactly(1000, 60);
        assertThat(stock(GACHIBOWLI, "DAIRY-003")).containsExactly(1000, 60);
    }

    @Test
    void duplicateReserveStock_sameEventId_isProcessedOnce() {
        UUID order = UUID.randomUUID();
        EventEnvelope command = envelope(order, new ReserveStock(order, MADHAPUR, List.of(new LineItem("VEG-001", 1)), 300));
        int before = reserved(MADHAPUR, "VEG-001");

        reservations.reserve(command, payload(command));
        reservations.reserve(command, payload(command));

        assertThat(replies(order)).hasSize(1);
        assertThat(reserved(MADHAPUR, "VEG-001")).isEqualTo(before + 1);
    }

    @Test
    void duplicateReserveStock_sameOrderNewEventId_reemitsTheOriginalOutcome() {
        UUID order = UUID.randomUUID();
        int before = reserved(MADHAPUR, "VEG-002");

        reserve(order, MADHAPUR, List.of(new LineItem("VEG-002", 2)));
        reserve(order, MADHAPUR, List.of(new LineItem("VEG-002", 2)));

        List<Record> replies = replies(order);
        assertThat(replies).hasSize(2).allMatch(StockReserved.class::isInstance);
        assertThat(((StockReserved) replies.get(0)).reservationId()).isEqualTo(((StockReserved) replies.get(1)).reservationId());
        assertThat(reserved(MADHAPUR, "VEG-002")).isEqualTo(before + 2);
    }

    @Test
    void concurrentReserveStockForOneOrder_withDifferentEventIds_reservesOnce() throws Exception {
        UUID order = UUID.randomUUID();
        int before = reserved(MADHAPUR, "VEG-003");
        CountDownLatch start = new CountDownLatch(1);
        ExecutorService pool = Executors.newFixedThreadPool(5);
        List<Future<?>> results = new ArrayList<>();
        try {
            for (int i = 0; i < 5; i++) {
                results.add(pool.submit((Callable<Void>) () -> {
                    start.await();
                    reserve(order, MADHAPUR, List.of(new LineItem("VEG-003", 3)));
                    return null;
                }));
            }
            start.countDown();
            for (Future<?> result : results) {
                try {
                    result.get(1, TimeUnit.MINUTES);
                } catch (java.util.concurrent.ExecutionException e) {
                    // The unique order_id rejected a racing insert and rolled its increment back.
                    // In production Kafka redelivers it; here the next call plays that role.
                    assertThat(e.getCause()).isInstanceOf(DuplicateKeyException.class);
                    reserve(order, MADHAPUR, List.of(new LineItem("VEG-003", 3)));
                }
            }
        } finally {
            pool.shutdownNow();
        }

        assertThat(jdbc.queryForObject("select count(*) from reservation where order_id = ?", Integer.class, order)).isOne();
        assertThat(reserved(MADHAPUR, "VEG-003")).isEqualTo(before + 3);
        assertThat(replies(order)).hasSize(5).allMatch(StockReserved.class::isInstance);
    }

    @Test
    void outOfStock_reportsEveryUnavailableSku_andKeepsNothingReserved() {
        UUID order = UUID.randomUUID();
        jdbc.update("update store_product set reserved = on_hand where store_id = ? and sku = 'BEV-001'", MADHAPUR);
        int dairyBefore = reserved(MADHAPUR, "DAIRY-004");
        try {
            reserve(order, MADHAPUR, List.of(new LineItem("DAIRY-004", 1), new LineItem("BEV-001", 1), new LineItem("NOPE-1", 1)));

            assertThat(lastReply(order)).isEqualTo(new StockReservationFailed(order, "OUT_OF_STOCK", List.of("BEV-001", "NOPE-1")));
            assertThat(reserved(MADHAPUR, "DAIRY-004")).isEqualTo(dairyBefore);   // rolled back
            assertThat(jdbc.queryForObject("select count(*) from reservation where order_id = ?", Integer.class, order)).isZero();
        } finally {
            jdbc.update("update store_product set reserved = 0 where store_id = ? and sku = 'BEV-001'", MADHAPUR);
        }
    }

    @Test
    void invalidRequestOrUnknownStore_isAnsweredWithAFailure() {
        UUID invalid = UUID.randomUUID();
        UUID noStore = UUID.randomUUID();

        reserve(invalid, MADHAPUR, List.of(new LineItem("VEG-001", 0)));
        reserve(noStore, UUID.randomUUID(), List.of(new LineItem("VEG-001", 1)));

        assertThat(lastReply(invalid)).isEqualTo(new StockReservationFailed(invalid, "INVALID_REQUEST", List.of()));
        assertThat(lastReply(noStore)).isEqualTo(new StockReservationFailed(noStore, "STORE_NOT_FOUND", List.of()));
    }

    @Test
    void expiryJob_releasesHeldStock_andEmitsReservationExpired_thenConfirmIsRefused() {
        UUID order = UUID.randomUUID();
        int before = reserved(MADHAPUR, "VEG-004");
        reserve(order, MADHAPUR, List.of(new LineItem("VEG-004", 2)));
        jdbc.update("update reservation set expires_at = now() - interval '1 second' where order_id = ?", order);

        expiryJob.run();

        assertThat(status(order)).isEqualTo("EXPIRED");
        assertThat(reserved(MADHAPUR, "VEG-004")).isEqualTo(before);
        assertThat(lastReply(order)).isEqualTo(new ReservationExpired(order));

        send(order, new ConfirmReservation(order));
        assertThat(lastReply(order)).isEqualTo(new ReservationExpired(order));
        assertThat(status(order)).isEqualTo("EXPIRED");
    }

    @Test
    void confirmThenCommit_movesStockOutOfOnHand() {
        UUID order = UUID.randomUUID();
        List<Integer> before = stock(MADHAPUR, "VEG-005");
        reserve(order, MADHAPUR, List.of(new LineItem("VEG-005", 2)));

        send(order, new ConfirmReservation(order));
        assertThat(lastReply(order)).isEqualTo(new ReservationConfirmed(order));
        assertThat(jdbc.queryForObject("select expires_at is null from reservation where order_id = ?", Boolean.class, order)).isTrue();

        send(order, new CommitStock(order));
        assertThat(lastReply(order)).isEqualTo(new StockCommitted(order));
        assertThat(status(order)).isEqualTo("COMMITTED");
        assertThat(stock(MADHAPUR, "VEG-005")).containsExactly(before.get(0) - 2, before.get(1));
    }

    @Test
    void releaseAfterCommit_isANoOpThatStillAcks() {
        UUID order = UUID.randomUUID();
        reserve(order, MADHAPUR, List.of(new LineItem("VEG-006", 1)));
        send(order, new ConfirmReservation(order));
        send(order, new CommitStock(order));
        List<Integer> afterCommit = stock(MADHAPUR, "VEG-006");

        send(order, new ReleaseStock(order, "LATE_COMPENSATION"));

        assertThat(lastReply(order)).isEqualTo(new StockReleased(order, "LATE_COMPENSATION"));
        assertThat(status(order)).isEqualTo("COMMITTED");
        assertThat(stock(MADHAPUR, "VEG-006")).isEqualTo(afterCommit);
    }

    @Test
    void release_returnsStockOnce_evenIfRepeated_andAcksWhenNothingWasHeld() {
        UUID order = UUID.randomUUID();
        UUID neverReserved = UUID.randomUUID();
        int before = reserved(MADHAPUR, "VEG-007");
        reserve(order, MADHAPUR, List.of(new LineItem("VEG-007", 3)));

        send(order, new ReleaseStock(order, "PAYMENT_FAILED"));
        send(order, new ReleaseStock(order, "PAYMENT_FAILED"));
        send(neverReserved, new ReleaseStock(neverReserved, "TIMEOUT"));

        assertThat(status(order)).isEqualTo("RELEASED");
        assertThat(reserved(MADHAPUR, "VEG-007")).isEqualTo(before);
        assertThat(lastReply(neverReserved)).isEqualTo(new StockReleased(neverReserved, "TIMEOUT"));
    }

    private void reserve(UUID order, UUID store, List<LineItem> items) {
        EventEnvelope command = envelope(order, new ReserveStock(order, store, items, 300));
        reservations.reserve(command, (ReserveStock) envelopes.payloadOf(command));
    }

    private void send(UUID order, Record command) {
        EventEnvelope envelope = envelope(order, command);
        switch (command) {
            case ConfirmReservation c -> reservations.confirm(envelope, c);
            case ReleaseStock c -> reservations.release(envelope, c);
            case CommitStock c -> reservations.commit(envelope, c);
            default -> throw new IllegalArgumentException(command.toString());
        }
    }

    private EventEnvelope envelope(UUID order, Record command) {
        return envelopes.wrap(command, order.toString(), order, null);
    }

    private ReserveStock payload(EventEnvelope envelope) {
        return (ReserveStock) envelopes.payloadOf(envelope);
    }

    private List<Record> replies(UUID order) {
        return jdbc.query("select payload::text from outbox where topic = 'inventory.events' and message_key = ? order by seq",
                (rs, n) -> envelopes.payloadOf(MessagingJson.MAPPER.readValue(rs.getString(1), EventEnvelope.class)),
                order.toString());
    }

    private Record lastReply(UUID order) {
        List<Record> replies = replies(order);
        assertThat(replies).as("replies for %s", order).isNotEmpty();
        return replies.getLast();
    }

    private List<Integer> stock(UUID store, String sku) {
        return jdbc.queryForObject("select on_hand, reserved from store_product where store_id = ? and sku = ?",
                (rs, n) -> List.of(rs.getInt(1), rs.getInt(2)), store, sku);
    }

    private int reserved(UUID store, String sku) {
        return stock(store, sku).get(1);
    }

    private String status(UUID order) {
        return jdbc.queryForObject("select status from reservation where order_id = ?", String.class, order);
    }
}
