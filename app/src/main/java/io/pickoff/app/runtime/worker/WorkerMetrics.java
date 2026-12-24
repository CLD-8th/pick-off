package io.pickoff.app.runtime.worker;

import io.pickoff.app.runtime.database.SettlementBacklogRepository;
import io.pickoff.app.runtime.serve.ServeProperties;
import io.prometheus.metrics.model.registry.MetricType;
import io.prometheus.metrics.model.registry.MultiCollector;
import io.prometheus.metrics.model.registry.PrometheusRegistry;
import io.prometheus.metrics.model.snapshots.GaugeSnapshot;
import io.prometheus.metrics.model.snapshots.GaugeSnapshot.GaugeDataPointSnapshot;
import io.prometheus.metrics.model.snapshots.Labels;
import io.prometheus.metrics.model.snapshots.MetricFamilyDescriptor;
import io.prometheus.metrics.model.snapshots.MetricMetadata;
import io.prometheus.metrics.model.snapshots.MetricSnapshots;
import java.util.List;
import java.util.Optional;
import java.util.Set;
import org.jspecify.annotations.Nullable;
import org.springframework.stereotype.Component;

@Component
public final class WorkerMetrics implements MultiCollector {
    private static final MetricMetadata INFLIGHT = new MetricMetadata("pickoff_worker_inflight", "Running workers on this pod");
    private static final MetricMetadata OPEN = new MetricMetadata("pickoff_settlement_open", "Open predictions on decided rounds");
    private static final MetricMetadata OLDEST = new MetricMetadata("pickoff_settlement_oldest_seconds", "Age of the oldest pending round decision");
    private final WorkerExecutors workers;
    private final SettlementBacklogRepository backlog;
    private final Labels site;
    private final Labels feedLabels;
    private final Labels settlementLabels;
    private volatile SettlementBacklogRepository.@Nullable Sample latest;

    public WorkerMetrics(WorkerExecutors workers, SettlementBacklogRepository backlog, ServeProperties settings,
                         Optional<PrometheusRegistry> registry) {
        this.workers = workers;
        this.backlog = backlog;
        site = Labels.of("site", settings.site());
        feedLabels = Labels.of("site", settings.site(), "kind", "feed");
        settlementLabels = Labels.of("site", settings.site(), "kind", "settlement");
        registry.ifPresent(prometheus -> prometheus.register(this));
    }

    void requestRefresh() {
        workers.submitLookup(WorkerExecutors.Lookup.SETTLEMENT_BACKLOG, () -> {
            try {
                latest = backlog.read();
            } catch (RuntimeException failure) {
                latest = null;
                throw failure;
            }
        });
    }

    @Override
    public MetricSnapshots collect() {
        // 한 스크레이프 도중 새 집계가 끝나도 두 값은 같은 DB 시점에서 읽는다.
        var sample = latest;
        return new MetricSnapshots(
                new GaugeSnapshot(INFLIGHT, List.of(point(workers.activeCollectors(), feedLabels),
                        point(workers.activeSettlers(), settlementLabels))),
                new GaugeSnapshot(OPEN, List.of(point(sample == null ? Double.NaN : sample.openCount(), site))),
                new GaugeSnapshot(OLDEST, List.of(point(sample == null ? Double.NaN : sample.oldestSeconds(), site))));
    }

    private static GaugeDataPointSnapshot point(double value, Labels labels) {
        return new GaugeDataPointSnapshot(value, labels, null);
    }

    @Override
    public List<MetricFamilyDescriptor> getMetricFamilyDescriptors() {
        return List.of(MetricFamilyDescriptor.of(MetricType.GAUGE, INFLIGHT, Set.of("kind", "site")),
                MetricFamilyDescriptor.of(MetricType.GAUGE, OPEN, Set.of("site")),
                MetricFamilyDescriptor.of(MetricType.GAUGE, OLDEST, Set.of("site")));
    }
}
