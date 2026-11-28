package fun.bm.mili.lmili.coordinator;

import fun.bm.mili.lmili.api.coordinator.ComponentState;
import fun.bm.mili.lmili.api.coordinator.CoordinatorComponent;
import fun.bm.mili.lmili.api.coordinator.CoordinatorHealth;
import org.junit.jupiter.api.Test;

import java.util.ArrayList;
import java.util.List;
import java.util.Set;
import java.util.concurrent.CopyOnWriteArrayList;
import java.util.concurrent.atomic.AtomicInteger;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotNull;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

/**
 * 中心协调器核心语义测试。
 *
 * <p>覆盖：依赖拓扑序启动、逆序停止、故障隔离、依赖缺失 fail-fast、
 * 能力注册/校验、事件派发与隔离、资源分配上限、重复注册拒绝。
 */
class MiliCoordinatorTest {

    /** 记录型测试组件 */
    private static final class TestComponent implements MiliComponent {
        private final String id;
        private final Set<String> deps;
        private final Set<String> requires;
        private final List<String> order;
        private final boolean failOnStart;
        private final AtomicInteger stopCount = new AtomicInteger();

        TestComponent(final String id,
                       final Set<String> deps,
                       final Set<String> requires,
                       final List<String> order,
                       final boolean failOnStart) {
            this.id = id;
            this.deps = deps;
            this.requires = requires;
            this.order = order;
            this.failOnStart = failOnStart;
        }

        TestComponent(final String id, final Set<String> deps, final List<String> order) {
            this(id, deps, Set.of(), order, false);
        }

        @Override
        public String id() {
            return this.id;
        }

        @Override
        public Set<String> dependencies() {
            return this.deps;
        }

        @Override
        public Set<String> requires() {
            return this.requires;
        }

        @Override
        public void onStart(final CoordinatorContext ctx) {
            if (this.failOnStart) {
                throw new IllegalStateException("boom: " + this.id);
            }
            this.order.add(this.id);
        }

        @Override
        public void onStop(final CoordinatorContext ctx) {
            this.stopCount.incrementAndGet();
            this.order.add("stop:" + this.id);
        }

        @Override
        public String healthDetail() {
            return "detail-" + this.id;
        }
    }

    @Test
    void startsComponentsInDependencyOrder() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<String> order = new CopyOnWriteArrayList<>();

        // 故意乱序注册，验证协调器按依赖排序而非注册顺序
        hub.register(new TestComponent("c", Set.of("b"), order));
        hub.register(new TestComponent("b", Set.of("a"), order));
        hub.register(new TestComponent("a", Set.of(), order));

        hub.start();

        assertEquals(List.of("a", "b", "c"), order);
        assertEquals(3, hub.health().started());
        assertEquals(0, hub.health().failed());
    }

    @Test
    void stopsComponentsInReverseDependencyOrder() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<String> order = new CopyOnWriteArrayList<>();

        hub.register(new TestComponent("a", Set.of(), order));
        hub.register(new TestComponent("b", Set.of("a"), order));

        hub.start();
        order.clear();
        hub.stop();

        // 先停消费者（b），再停生产者（a）
        assertEquals(List.of("stop:b", "stop:a"), order);
        assertEquals(2, hub.health().stopped());
    }

    @Test
    void isolatesFailureToSingleComponent() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<String> order = new CopyOnWriteArrayList<>();

        hub.register(new TestComponent("ok1", Set.of(), Set.of(), order, false));
        hub.register(new TestComponent("bad", Set.of(), Set.of(), order, true));
        hub.register(new TestComponent("ok2", Set.of(), Set.of(), order, false));

        hub.start();

        // 失败组件不影响其它组件
        assertEquals(2, hub.health().started());
        assertEquals(1, hub.health().failed());
        assertTrue(order.contains("ok1"));
        assertTrue(order.contains("ok2"));
        assertFalse(order.contains("bad"));

        final CoordinatorComponent bad = hub.component("bad").orElseThrow();
        assertEquals(ComponentState.FAILED, bad.state());
        assertNotNull(bad.detail());
        assertTrue(bad.detail().contains("start failed"));
    }

    @Test
    void failsComponentWithMissingDependency() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<String> order = new CopyOnWriteArrayList<>();

        hub.register(new TestComponent("orphan", Set.of("nonexistent"), order));
        hub.start();

        assertEquals(1, hub.health().failed());
        final CoordinatorComponent c = hub.component("orphan").orElseThrow();
        assertEquals(ComponentState.FAILED, c.state());
        assertTrue(c.detail().contains("missing dependency component"));
    }

    @Test
    void failsComponentWhenDependencyFailed() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<String> order = new CopyOnWriteArrayList<>();

        hub.register(new TestComponent("bad", Set.of(), Set.of(), order, true));
        hub.register(new TestComponent("child", Set.of("bad"), Set.of(), order, false));

        hub.start();

        // 依赖失败的组件也失败（fail-fast），但它自己不会崩溃
        assertEquals(2, hub.health().failed());
        final CoordinatorComponent child = hub.component("child").orElseThrow();
        assertTrue(child.detail().contains("dependency not started"));
    }

    @Test
    void failsComponentWithMissingRequiredCapability() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<String> order = new CopyOnWriteArrayList<>();

        hub.register(new TestComponent("needy", Set.of(), Set.of("absent.cap"), order, false));
        hub.start();

        assertEquals(1, hub.health().failed());
        assertTrue(hub.component("needy").orElseThrow().detail().contains("missing required capability"));
    }

    @Test
    void resolvesCapabilityAcrossComponents() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<String> order = new CopyOnWriteArrayList<>();

        hub.register(new MiliComponent() {
            @Override
            public String id() {
                return "provider";
            }

            @Override
            public Set<String> provides() {
                return Set.of("demo.cap");
            }

            @Override
            public void onStart(final CoordinatorContext ctx) {
                ctx.provide("demo.cap", "hello");
                order.add("provider");
            }
        });

        final List<String> seen = new ArrayList<>();
        hub.register(new MiliComponent() {
            @Override
            public String id() {
                return "consumer";
            }

            @Override
            public Set<String> dependencies() {
                return Set.of("provider");
            }

            @Override
            public Set<String> requires() {
                return Set.of("demo.cap");
            }

            @Override
            public void onStart(final CoordinatorContext ctx) {
                seen.add(ctx.requireCapability("demo.cap"));
                order.add("consumer");
            }
        });

        hub.start();

        assertEquals(List.of("hello"), seen);
        assertEquals(List.of("provider", "consumer"), order);
        assertNotNull(hub.findCapability("demo.cap"));
        assertNull(hub.findCapability("no.such.cap"));
    }

    @Test
    void publishesEventsToSubscribers() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<String> received = new CopyOnWriteArrayList<>();

        hub.subscribeInternal("demo.topic", String.class, received::add);
        final int notified = hub.publish("demo.topic", "payload");

        assertEquals(1, notified);
        assertEquals(List.of("payload"), received);
    }

    @Test
    void isolatesSubscriberException() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<String> received = new CopyOnWriteArrayList<>();

        hub.subscribeInternal("demo.topic", String.class, s -> {
            throw new IllegalStateException("listener boom");
        });
        hub.subscribeInternal("demo.topic", String.class, received::add);

        // 抛异常的订阅者不影响其它订阅者，也不影响发布者
        final int notified = hub.publish("demo.topic", "payload");

        assertEquals(1, notified);
        assertEquals(List.of("payload"), received);
    }

    @Test
    void skipsSubscribersWithMismatchedType() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<Object> received = new CopyOnWriteArrayList<>();

        hub.subscribeInternal("demo.topic", Integer.class, received::add);
        final int notified = hub.publish("demo.topic", "a string");

        assertEquals(0, notified);
        assertTrue(received.isEmpty());
    }

    @Test
    void allocatesWithinPoolCapacity() {
        final MiliCoordinator hub = new MiliCoordinator();
        hub.createPool("io.workers", 4);

        assertEquals(3, hub.allocate("io.workers", 3));
        // 池已满：超额申请返回 0
        assertEquals(1, hub.allocate("io.workers", 3));
        assertEquals(0, hub.allocate("io.workers", 1));
    }

    @Test
    void allocatesWithoutPoolUnbounded() {
        final MiliCoordinator hub = new MiliCoordinator();
        assertEquals(100, hub.allocate("unbounded", 100));
        assertEquals(0, hub.allocate("unbounded", 0));
        assertEquals(0, hub.allocate("unbounded", -5));
    }

    @Test
    void rejectsDuplicateComponentId() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<String> order = new CopyOnWriteArrayList<>();
        hub.register(new TestComponent("dup", Set.of(), order));

        assertThrows(IllegalStateException.class,
                () -> hub.register(new TestComponent("dup", Set.of(), order)));
    }

    @Test
    void startAndStopAreIdempotent() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<String> order = new CopyOnWriteArrayList<>();
        hub.register(new TestComponent("a", Set.of(), order));

        hub.start();
        hub.start();
        assertEquals(1, order.size());

        order.clear();
        hub.stop();
        hub.stop();
        assertEquals(List.of("stop:a"), order);
    }

    @Test
    void reportsHealthSnapshot() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<String> order = new CopyOnWriteArrayList<>();
        hub.register(new TestComponent("a", Set.of(), order));
        hub.register(new TestComponent("b", Set.of("a"), order));

        hub.start();
        final CoordinatorHealth health = hub.health();

        assertEquals(2, health.total());
        assertEquals(2, health.started());
        assertEquals(0, health.failed());
        assertTrue(health.isHealthy());
    }

    @Test
    void handlesDependencyCycleWithoutLosingComponents() {
        final MiliCoordinator hub = new MiliCoordinator();
        final List<String> order = new CopyOnWriteArrayList<>();

        // a -> b -> a 形成环
        hub.register(new TestComponent("a", Set.of("b"), order));
        hub.register(new TestComponent("b", Set.of("a"), order));

        hub.start();

        // 环不应导致组件丢失或整体崩溃
        assertEquals(2, hub.components().size());
    }
}
