package br.com.technapratica.techshop.events;

import org.apache.kafka.clients.admin.NewTopic;
import org.apache.kafka.common.TopicPartition;
import org.apache.kafka.common.header.Header;
import org.apache.kafka.common.header.internals.RecordHeader;
import org.apache.kafka.common.header.internals.RecordHeaders;
import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;
import org.springframework.kafka.config.TopicBuilder;
import org.springframework.kafka.core.KafkaAdmin;
import org.springframework.kafka.core.KafkaTemplate;
import org.springframework.kafka.listener.DeadLetterPublishingRecoverer;
import org.springframework.kafka.listener.DefaultErrorHandler;
import org.springframework.util.backoff.FixedBackOff;

import java.nio.charset.StandardCharsets;
import java.util.ArrayList;
import java.util.List;

@Configuration
public class KafkaConfig {

    /** 7 tópicos de domínio + 7 Dead Letter Topics, 3 partições cada. */
    @Bean
    public KafkaAdmin.NewTopics techshopTopics() {
        List<NewTopic> topics = new ArrayList<>();
        for (String t : Topics.all()) {
            topics.add(TopicBuilder.name(t).partitions(Topics.PARTITIONS).replicas(1).build());
            topics.add(TopicBuilder.name(t + Topics.DLT_SUFFIX).partitions(Topics.PARTITIONS).replicas(1).build());
        }
        return new KafkaAdmin.NewTopics(topics.toArray(new NewTopic[0]));
    }

    /**
     * Mensagem que falha: 2 novas tentativas com 500 ms; depois vai para &lt;tópico&gt;.DLT (mesma partição),
     * com a exceção nos cabeçalhos. O consumidor segue em frente: um "veneno" não trava a partição.
     */
    @Bean
    public DefaultErrorHandler kafkaErrorHandler(KafkaTemplate<String, String> template) {
        DeadLetterPublishingRecoverer recoverer = new DeadLetterPublishingRecoverer(template,
                (rec, ex) -> new TopicPartition(rec.topic() + Topics.DLT_SUFFIX, rec.partition()));
        recoverer.setHeadersFunction((rec, ex) -> {
            Throwable t = ex;
            while (t.getCause() != null) t = t.getCause();
            String cause = t.getClass().getSimpleName() + ": " + t.getMessage();
            return new RecordHeaders(new Header[]{new RecordHeader("x-root-cause", cause.getBytes(StandardCharsets.UTF_8))});
        });
        return new DefaultErrorHandler(recoverer, new FixedBackOff(500L, 2L));
    }
}
