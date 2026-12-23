package pl.feelcodes.elevator.api.elevator;

import org.junit.jupiter.api.Test;
import org.reactivestreams.Subscription;
import pl.feelcodes.elevator.common.dto.DoorStateDto;
import pl.feelcodes.elevator.common.dto.ElevatorStateDto;
import reactor.core.publisher.BaseSubscriber;
import reactor.core.publisher.Flux;

import java.util.ArrayList;
import java.util.List;
import java.util.function.IntConsumer;
import java.util.function.IntFunction;
import java.util.stream.IntStream;

import static org.assertj.core.api.Assertions.assertThat;

class StalledClientTest {

    private static final int EVENTS = 1000;

    @Test
    void a_stalled_elevator_client_does_not_starve_the_others() {
        ElevatorStateStore store = new ElevatorStateStore();
        IntFunction<ElevatorStateDto> state = floor -> new ElevatorStateDto("e1", "Up", "Moving", floor, false);
        assertIsolated(store.changes(), floor -> store.put("e1", state.apply(floor)), state);
    }

    @Test
    void a_stalled_door_client_does_not_starve_the_others() {
        DoorStateStore store = new DoorStateStore();
        IntFunction<DoorStateDto> state = floor -> new DoorStateDto("e1", floor, "Open");
        assertIsolated(store.changes(), floor -> store.put("e1", state.apply(floor)), state);
    }

    private static <T> void assertIsolated(Flux<T> changes, IntConsumer emit, IntFunction<T> state) {
        Client<T> stalled = new Client<>(0);
        Client<T> healthy = new Client<>(Long.MAX_VALUE);
        changes.subscribe(stalled);
        changes.subscribe(healthy);

        IntStream.range(0, EVENTS).forEach(emit);

        assertThat(healthy.seen).containsExactlyElementsOf(IntStream.range(0, EVENTS).mapToObj(state).toList());
        assertThat(stalled.seen).isEmpty();

        stalled.request(Long.MAX_VALUE);
        assertThat(stalled.seen).hasSizeLessThan(EVENTS).endsWith(state.apply(EVENTS - 1));
        assertThat(stalled.isDisposed()).isFalse();
    }

    private static final class Client<T> extends BaseSubscriber<T> {
        private final long initialDemand;
        private final List<T> seen = new ArrayList<>();

        private Client(long initialDemand) {
            this.initialDemand = initialDemand;
        }

        @Override
        protected void hookOnSubscribe(Subscription subscription) {
            if (initialDemand > 0) {
                subscription.request(initialDemand);
            }
        }

        @Override
        protected void hookOnNext(T value) {
            seen.add(value);
        }
    }
}
