package grid;

import com.fasterxml.jackson.databind.ObjectMapper;
import com.mongodb.client.model.IndexOptions;
import com.mongodb.client.model.ReplaceOptions;
import io.micrometer.core.instrument.MeterRegistry;
import jakarta.annotation.PreDestroy;
import org.bson.Document;
import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.slf4j.MDC;
import org.springframework.amqp.core.*;
import org.springframework.amqp.rabbit.annotation.RabbitListener;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.ObjectProvider;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Bean;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Component;

import java.io.IOException;
import java.time.Duration;
import java.util.Date;
import java.util.Set;
import java.util.UUID;
import java.util.concurrent.*;

@Component
public class Dispatch {
    static final String READY = "taskgrid.ready", DEAD = "taskgrid.dead";
    private static final Logger log = LoggerFactory.getLogger(Dispatch.class);
    private final ObjectProvider<Engine> engine;
    private final ObjectProvider<RabbitTemplate> rabbit;
    private final ObjectProvider<MongoTemplate> mongo;
    private final ObjectMapper json;
    private final MeterRegistry metrics;
    private final boolean local;
    private final Set<Ticket> pending = ConcurrentHashMap.newKeySet();
    private final ThreadPoolExecutor pool = new ThreadPoolExecutor(4, 4, 0, TimeUnit.SECONDS,
            new ArrayBlockingQueue<>(32), Thread.ofPlatform().name("local-worker-", 0).factory());
    private volatile boolean indexed;

    record Ticket(UUID run, String node) {}

    Dispatch(ObjectProvider<Engine> engine, ObjectProvider<RabbitTemplate> rabbit,
             ObjectProvider<MongoTemplate> mongo, ObjectMapper json, MeterRegistry metrics,
             @Value("${GRID_MODE:all}") String mode) {
        this.engine = engine;
        this.rabbit = rabbit;
        this.mongo = mongo;
        this.json = json;
        this.metrics = metrics;
        local = mode.equals("all");
    }

    @Bean
    Declarables queues() {
        return new Declarables(QueueBuilder.durable(DEAD).build(),
                QueueBuilder.durable(READY).maxPriority(9).ttl(60000).deadLetterExchange("")
                        .deadLetterRoutingKey(DEAD).build());
    }

    public void send(UUID run, String node, int priority) {
        var ticket = new Ticket(run, node);
        if (!local) {
            publish(READY, ticket, priority);
        } else if (pending.add(ticket)) {
            long sent = System.currentTimeMillis();
            try {
                pool.execute(() -> {
                    try { consume(ticket, sent); }
                    finally { pending.remove(ticket); }
                });
            } catch (RejectedExecutionException full) {
                pending.remove(ticket); // The SQL readiness scan will offer it again.
            }
        }
    }

    public void dead(UUID run, String node, String error) {
        metrics.counter("taskgrid.dead").increment();
        // Error text stays in workspace-scoped SQL records, never broker headers.
        if (!local) publish(DEAD, new Ticket(run, node), 0);
    }

    private void publish(String queue, Ticket ticket, int priority) {
        try {
            var props = new MessageProperties();
            props.setContentType(MessageProperties.CONTENT_TYPE_JSON);
            props.setPriority(Math.clamp(priority, 0, 9));
            props.setCorrelationId(ticket.run().toString());
            props.setTimestamp(new Date());
            props.setDeliveryMode(MessageDeliveryMode.PERSISTENT);
            rabbit.getObject().send(queue, new Message(json.writeValueAsBytes(ticket), props));
        } catch (IOException | RuntimeException failure) {
            metrics.counter("taskgrid.publish.errors", "queue", queue).increment();
            log.warn("Publish failed queue={} run={} cause={}", queue, ticket.run(), failure.getClass().getSimpleName());
        }
    }

    private void consume(Ticket ticket, long sent) {
        try (var ignored = MDC.putCloseable("runId", ticket.run().toString())) {
            metrics.timer("taskgrid.delivery").record(Math.max(0, System.currentTimeMillis() - sent), TimeUnit.MILLISECONDS);
            engine.getObject().claim(ticket.run(), ticket.node());
            metrics.counter("taskgrid.consumed").increment();
        }
    }

    public void archive(UUID run, String node, Object output) {
        if (local) return;
        try {
            var collection = mongo.getObject().getCollection("payloads");
            if (!indexed) {
                collection.createIndex(new Document("createdAt", 1), new IndexOptions().expireAfter(7L, TimeUnit.DAYS));
                indexed = true;
            }
            var id = new Document("_id", run + ":" + node);
            var payload = new Document(id).append("createdAt", new Date()).append("json", json.writeValueAsString(output));
            collection.replaceOne(id, payload, new ReplaceOptions().upsert(true));
        } catch (IOException | RuntimeException failure) {
            metrics.counter("taskgrid.archive.errors").increment();
            log.warn("Optional archive failed run={} cause={}", run, failure.getClass().getSimpleName());
        }
    }

    @PreDestroy
    void shutdown() { pool.shutdownNow(); }

    @Component
    @ConditionalOnProperty(name = "GRID_MODE", havingValue = "worker")
    static class Worker {
        private final Dispatch dispatch;
        private final StringRedisTemplate redis;
        private final String key = "taskgrid:worker:" + UUID.randomUUID();

        Worker(Dispatch dispatch, StringRedisTemplate redis) {
            this.dispatch = dispatch;
            this.redis = redis;
        }

        @Scheduled(fixedDelay = 5000)
        void heartbeat() {
            redis.opsForValue().set(key, Long.toString(System.currentTimeMillis()), Duration.ofSeconds(15));
        }

        @RabbitListener(queues = READY, concurrency = "4")
        void receive(Message message) {
            try {
                Ticket ticket = dispatch.json.readValue(message.getBody(), Ticket.class);
                var sent = message.getMessageProperties().getTimestamp();
                if (ticket.run() == null || ticket.node() == null || sent == null)
                    throw new IllegalArgumentException("Malformed ticket");
                dispatch.consume(ticket, sent.getTime());
            } catch (IOException | RuntimeException failure) {
                // Reject poison messages instead of requeue loops. SQL recovers valid unclaimed work.
                throw new org.springframework.amqp.AmqpRejectAndDontRequeueException("Delivery rejected", failure);
            }
        }
    }
}
