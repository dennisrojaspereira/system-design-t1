package br.com.technapratica.techshop.events;

import br.com.technapratica.techshop.lab.LabSettings;
import br.com.technapratica.techshop.lab.S;
import br.com.technapratica.techshop.lab.Timeline;
import br.com.technapratica.techshop.observability.LabMetrics;
import org.apache.kafka.clients.admin.AdminClient;
import org.apache.kafka.clients.admin.AdminClientConfig;
import org.apache.kafka.clients.admin.ConsumerGroupDescription;
import org.apache.kafka.clients.admin.ListOffsetsResult;
import org.apache.kafka.clients.admin.OffsetSpec;
import org.apache.kafka.clients.admin.RecordsToDelete;
import org.apache.kafka.clients.consumer.ConsumerConfig;
import org.apache.kafka.clients.consumer.ConsumerRecord;
import org.apache.kafka.clients.consumer.ConsumerRecords;
import org.apache.kafka.clients.consumer.KafkaConsumer;
import org.apache.kafka.clients.consumer.OffsetAndMetadata;
import org.apache.kafka.clients.producer.ProducerRecord;
import org.apache.kafka.common.ConsumerGroupState;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.serialization.StringDeserializer;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.context.event.ApplicationReadyEvent;
import org.springframework.context.event.EventListener;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.MessageListenerContainer;
import org.springframework.kafka.config.KafkaListenerEndpointRegistry;
import org.springframework.kafka.support.KafkaHeaders;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;

import java.nio.charset.StandardCharsets;
import java.time.Duration;
import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.TimeUnit;

/** Operações de laboratório sobre o Kafka: lag, pausa, reprocessamento, DLT e limpeza dos tópicos no reset. */
@Service
public class KafkaOps {
    private static final Logger log = LoggerFactory.getLogger(KafkaOps.class);

    public static final Map<String, List<String>> GROUPS = new LinkedHashMap<>();
    static {
        GROUPS.put("inventory-service", List.of(Topics.ORDER_CREATED, Topics.ORDER_CANCELLED));
        GROUPS.put("payments-service", List.of(Topics.STOCK_RESERVED));
        GROUPS.put("orders-service", List.of(Topics.PAYMENT_CONFIRMED, Topics.PAYMENT_FAILED, Topics.REFUND_CONFIRMED));
        GROUPS.put("ledger-service", List.of(Topics.PAYMENT_CONFIRMED, Topics.REFUND_CONFIRMED));
        GROUPS.put("notifications-service", List.of(Topics.PAYMENT_CONFIRMED, Topics.ORDER_CANCELLED, Topics.REFUND_CONFIRMED));
        GROUPS.put("analytics-service", Topics.all());
    }

    private final String bootstrap;
    private final boolean enabled;
    private final KafkaListenerEndpointRegistry registry;
    private final KafkaTemplate<String, String> template;
    private final LabSettings settings;
    private final Timeline timeline;
    private final LabMetrics metrics;
    private final JdbcTemplate jdbc;
    private volatile AdminClient admin;
    private volatile List<Map<String, Object>> lastLag = List.of();

    public KafkaOps(@Value("${spring.kafka.bootstrap-servers}") String bootstrap, @Value("${techshop.kafka.enabled}") boolean enabled,
                    KafkaListenerEndpointRegistry registry, KafkaTemplate<String, String> template, LabSettings settings,
                    Timeline timeline, LabMetrics metrics, JdbcTemplate jdbc) {
        this.bootstrap = bootstrap;
        this.enabled = enabled;
        this.registry = registry;
        this.template = template;
        this.settings = settings;
        this.timeline = timeline;
        this.metrics = metrics;
        this.jdbc = jdbc;
    }

    private AdminClient admin() {
        if (admin == null) {
            synchronized (this) {
                if (admin == null) {
                    admin = AdminClient.create(Map.of(AdminClientConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap,
                            AdminClientConfig.REQUEST_TIMEOUT_MS_CONFIG, 5000, AdminClientConfig.DEFAULT_API_TIMEOUT_MS_CONFIG, 8000));
                }
            }
        }
        return admin;
    }

    @EventListener(ApplicationReadyEvent.class)
    void applyPause() {
        if (enabled && settings.bool(S.ANALYTICS_PAUSED)) container("analytics").pause();
    }

    private MessageListenerContainer container(String id) {
        MessageListenerContainer c = registry.getListenerContainer(id);
        if (c == null) throw new IllegalStateException("Consumidor não encontrado: " + id);
        return c;
    }

    private static List<TopicPartition> partitions(Collection<String> topics) {
        List<TopicPartition> l = new ArrayList<>();
        for (String t : topics) for (int p = 0; p < Topics.PARTITIONS; p++) l.add(new TopicPartition(t, p));
        return l;
    }

    private Map<TopicPartition, Long> offsets(Collection<TopicPartition> tps, OffsetSpec spec) throws Exception {
        Map<TopicPartition, OffsetSpec> req = new HashMap<>();
        tps.forEach(tp -> req.put(tp, spec));
        Map<TopicPartition, ListOffsetsResult.ListOffsetsResultInfo> r = admin().listOffsets(req).all().get(5, TimeUnit.SECONDS);
        Map<TopicPartition, Long> out = new HashMap<>();
        r.forEach((k, v) -> out.put(k, v.offset()));
        return out;
    }

    @Scheduled(fixedDelay = 2000, initialDelay = 8000)
    void refreshLag() {
        if (!enabled) return;
        try {
            lastLag = computeLag();
            Map<String, Long> byGroup = new LinkedHashMap<>();
            for (Map<String, Object> r : lastLag) byGroup.merge((String) r.get("group"), (Long) r.get("lag"), Long::sum);
            byGroup.forEach(metrics::lag);
        } catch (Exception e) {
            log.debug("Lag indisponível: {}", e.getMessage());
        }
    }

    public List<Map<String, Object>> lag() {
        return lastLag;
    }

    private List<Map<String, Object>> computeLag() throws Exception {
        List<TopicPartition> all = partitions(Topics.all());
        Map<TopicPartition, Long> ends = offsets(all, OffsetSpec.latest());
        Map<TopicPartition, Long> begins = offsets(all, OffsetSpec.earliest());
        List<Map<String, Object>> rows = new ArrayList<>();
        for (var g : GROUPS.entrySet()) {
            Map<TopicPartition, OffsetAndMetadata> committed = admin().listConsumerGroupOffsets(g.getKey())
                    .partitionsToOffsetAndMetadata().get(5, TimeUnit.SECONDS);
            for (TopicPartition tp : partitions(g.getValue())) {
                long end = ends.getOrDefault(tp, 0L);
                OffsetAndMetadata c = committed.get(tp);
                long pos = c != null ? c.offset() : begins.getOrDefault(tp, 0L);
                Map<String, Object> m = new LinkedHashMap<>();
                m.put("group", g.getKey());
                m.put("topic", tp.topic());
                m.put("partition", tp.partition());
                m.put("endOffset", end);
                m.put("committed", c != null ? c.offset() : null);
                m.put("lag", Math.max(0, end - pos));
                rows.add(m);
            }
        }
        return rows;
    }

    public List<Map<String, Object>> topics() throws Exception {
        List<String> names = new ArrayList<>(Topics.all());
        names.addAll(Topics.dlts());
        List<TopicPartition> tps = partitions(names);
        Map<TopicPartition, Long> ends = offsets(tps, OffsetSpec.latest());
        Map<TopicPartition, Long> begins = offsets(tps, OffsetSpec.earliest());
        List<Map<String, Object>> out = new ArrayList<>();
        for (String t : names) {
            List<Map<String, Object>> parts = new ArrayList<>();
            long total = 0;
            for (int p = 0; p < Topics.PARTITIONS; p++) {
                TopicPartition tp = new TopicPartition(t, p);
                long n = ends.getOrDefault(tp, 0L) - begins.getOrDefault(tp, 0L);
                total += n;
                parts.add(Map.of("partition", p, "begin", begins.getOrDefault(tp, 0L), "end", ends.getOrDefault(tp, 0L), "messages", n));
            }
            out.add(Map.of("topic", t, "messages", total, "partitions", parts, "dlt", t.endsWith(Topics.DLT_SUFFIX)));
        }
        return out;
    }

    public List<Map<String, Object>> groups() throws Exception {
        Map<String, ConsumerGroupDescription> d = admin().describeConsumerGroups(GROUPS.keySet()).all().get(5, TimeUnit.SECONDS);
        List<Map<String, Object>> out = new ArrayList<>();
        for (var e : d.entrySet()) {
            List<String> members = new ArrayList<>();
            e.getValue().members().forEach(m -> members.add(m.clientId() + " → " + m.assignment().topicPartitions().stream()
                    .map(tp -> tp.topic().replace("techshop.", "") + "#" + tp.partition()).sorted().toList()));
            MessageListenerContainer c = registry.getListenerContainer(e.getKey().replace("-service", ""));
            out.add(Map.of("group", e.getKey(), "state", e.getValue().state().toString(), "members", members,
                    "paused", c != null && c.isContainerPaused(), "running", c != null && c.isRunning()));
        }
        return out;
    }

    public void pauseAnalytics() {
        container("analytics").pause();
        settings.set(S.ANALYTICS_PAUSED, "true");
        timeline.event("CONSUMER_PAUSED", "kafka").warn().title("Consumidor analytics-service pausado")
                .detail("Os eventos continuam chegando; o lag do grupo vai crescer.").emit();
    }

    public void resumeAnalytics() {
        container("analytics").resume();
        settings.set(S.ANALYTICS_PAUSED, "false");
        timeline.event("CONSUMER_RESUMED", "kafka").success().title("Consumidor analytics-service retomado")
                .detail("Ele continua do último offset confirmado: nada se perde.").emit();
    }

    public void resumeAnalyticsQuietly() {
        MessageListenerContainer c = registry.getListenerContainer("analytics");
        if (c != null && c.isContainerPaused()) c.resume();
    }

    /** Volta os offsets do grupo analytics para o início e reconstrói a projeção do zero. */
    public void reprocessAnalytics() throws Exception {
        MessageListenerContainer c = container("analytics");
        c.stop();
        for (int i = 0; i < 20; i++) {
            ConsumerGroupDescription d = admin().describeConsumerGroups(List.of("analytics-service")).all().get(5, TimeUnit.SECONDS)
                    .get("analytics-service");
            if (d.state() == ConsumerGroupState.EMPTY || d.state() == ConsumerGroupState.DEAD) break;
            Thread.sleep(500);
        }
        List<TopicPartition> tps = partitions(Topics.all());
        Map<TopicPartition, Long> begins = offsets(tps, OffsetSpec.earliest());
        Map<TopicPartition, OffsetAndMetadata> target = new HashMap<>();
        begins.forEach((tp, off) -> target.put(tp, new OffsetAndMetadata(off)));
        admin().alterConsumerGroupOffsets("analytics-service", target).all().get(5, TimeUnit.SECONDS);
        jdbc.update("delete from analytics_counters");
        settings.set(S.ANALYTICS_PAUSED, "false");
        c.start();
        timeline.event("REPROCESS", "kafka").warn().title("Reprocessamento do analytics-service")
                .detail("Offsets voltaram ao início de todas as partições; a projeção analytics_counters é reconstruída a partir do log.").emit();
    }

    private KafkaConsumer<String, String> rawConsumer() {
        Map<String, Object> p = new HashMap<>();
        p.put(ConsumerConfig.BOOTSTRAP_SERVERS_CONFIG, bootstrap);
        p.put(ConsumerConfig.KEY_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        p.put(ConsumerConfig.VALUE_DESERIALIZER_CLASS_CONFIG, StringDeserializer.class);
        p.put(ConsumerConfig.ENABLE_AUTO_COMMIT_CONFIG, false);
        p.put(ConsumerConfig.CLIENT_ID_CONFIG, "lab-dlt-reader-" + UUID.randomUUID().toString().substring(0, 6));
        return new KafkaConsumer<>(p);
    }

    public List<Map<String, Object>> dltMessages() {
        List<Map<String, Object>> out = new ArrayList<>();
        Set<String> done = Set.copyOf(jdbc.queryForList(
                "select topic || ':' || kafka_partition || ':' || kafka_offset from dlt_reprocessed", String.class));
        try (KafkaConsumer<String, String> c = rawConsumer()) {
            List<TopicPartition> tps = partitions(Topics.dlts());
            c.assign(tps);
            c.seekToBeginning(tps);
            int empty = 0;
            while (empty < 2 && out.size() < 100) {
                ConsumerRecords<String, String> recs = c.poll(Duration.ofMillis(600));
                if (recs.isEmpty()) { empty++; continue; }
                for (ConsumerRecord<String, String> r : recs) {
                    Map<String, Object> m = new LinkedHashMap<>();
                    m.put("topic", r.topic());
                    m.put("partition", r.partition());
                    m.put("offset", r.offset());
                    m.put("key", r.key());
                    m.put("value", r.value());
                    m.put("originalTopic", header(r, KafkaHeaders.DLT_ORIGINAL_TOPIC));
                    m.put("group", header(r, KafkaHeaders.DLT_ORIGINAL_CONSUMER_GROUP));
                    m.put("error", header(r, "x-root-cause") != null ? header(r, "x-root-cause") : header(r, KafkaHeaders.DLT_EXCEPTION_MESSAGE));
                    m.put("reprocessed", done.contains(r.topic() + ":" + r.partition() + ":" + r.offset()));
                    out.add(m);
                }
            }
        }
        return out;
    }

    public void reprocessDlt(String topic, int partition, long offset) throws Exception {
        try (KafkaConsumer<String, String> c = rawConsumer()) {
            TopicPartition tp = new TopicPartition(topic, partition);
            c.assign(List.of(tp));
            c.seek(tp, offset);
            ConsumerRecords<String, String> recs = c.poll(Duration.ofSeconds(3));
            for (ConsumerRecord<String, String> r : recs) {
                if (r.offset() != offset) continue;
                String original = header(r, KafkaHeaders.DLT_ORIGINAL_TOPIC);
                if (original == null) original = topic.replace(Topics.DLT_SUFFIX, "");
                ProducerRecord<String, String> out = new ProducerRecord<>(original, r.key(), r.value());
                template.send(out).get(5, TimeUnit.SECONDS);
                jdbc.update("insert into dlt_reprocessed(topic, kafka_partition, kafka_offset) values (?,?,?) on conflict do nothing",
                        topic, partition, offset);
                timeline.event("DLT_REPROCESSED", "kafka").flow("kafka>ledger").warn()
                        .title("Mensagem do DLT reenviada para " + original)
                        .detail("Todos os grupos recebem de novo; os idempotentes ignoram o que já aplicaram.").emit();
                return;
            }
        }
        throw new IllegalArgumentException("Mensagem não encontrada no DLT");
    }

    /** Evento com valor inválido: o ledger rejeita, tenta 3 vezes e manda para o DLT. */
    public void publishPoison() throws Exception {
        UUID orderId = UUID.randomUUID();
        String json = "{\"eventId\":\"" + UUID.randomUUID() + "\",\"eventType\":\"PaymentConfirmed\",\"occurredAt\":\"" + java.time.Instant.now() + "\","
                + "\"correlationId\":\"poison\",\"orderId\":\"" + orderId + "\",\"sagaMode\":\"ORCHESTRATED\",\"idempotent\":true,"
                + "\"data\":{\"intentId\":\"" + UUID.randomUUID() + "\",\"chargeId\":\"ch_poison\",\"customerId\":\"lia\",\"amountCents\":-100,\"currency\":\"BRL\"}}";
        template.send(Topics.PAYMENT_CONFIRMED, orderId.toString(), json).get(5, TimeUnit.SECONDS);
        timeline.event("POISON_PUBLISHED", "kafka").flow("kafka>ledger").error().order(orderId)
                .title("Mensagem envenenada publicada em payment-confirmed")
                .detail("amountCents = -100. O ledger vai rejeitar, tentar de novo e enviar para o DLT.").emit();
    }

    /** Reset do laboratório: apaga as mensagens de todos os tópicos (deleteRecords até o fim). */
    public void truncateTopics() {
        if (!enabled) return;
        try {
            List<String> names = new ArrayList<>(Topics.all());
            names.addAll(Topics.dlts());
            Map<TopicPartition, Long> ends = offsets(partitions(names), OffsetSpec.latest());
            Map<TopicPartition, RecordsToDelete> del = new HashMap<>();
            ends.forEach((tp, off) -> { if (off > 0) del.put(tp, RecordsToDelete.beforeOffset(off)); });
            if (!del.isEmpty()) admin().deleteRecords(del).all().get(10, TimeUnit.SECONDS);
        } catch (Exception e) {
            log.warn("Não foi possível limpar os tópicos: {}", e.getMessage());
        }
    }

    private static String header(ConsumerRecord<String, String> r, String name) {
        Header h = r.headers().lastHeader(name);
        return h == null ? null : new String(h.value(), StandardCharsets.UTF_8);
    }
}
