package grid;

import org.bson.Document;
import org.junit.jupiter.api.Test;
import org.springframework.amqp.core.Message;
import org.springframework.amqp.rabbit.core.RabbitTemplate;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.data.mongodb.core.MongoTemplate;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.test.context.DynamicPropertyRegistry;
import org.springframework.test.context.DynamicPropertySource;
import org.testcontainers.containers.GenericContainer;
import org.testcontainers.junit.jupiter.Container;
import org.testcontainers.junit.jupiter.Testcontainers;
import org.testcontainers.postgresql.PostgreSQLContainer;

import java.time.Duration;
import java.util.UUID;
import static org.junit.jupiter.api.Assertions.*;
import static org.awaitility.Awaitility.await;

@Testcontainers(disabledWithoutDocker = true, parallel = true)
@SpringBootTest(properties = {"GRID_MODE=api", "spring.rabbitmq.username=runner", "spring.rabbitmq.password=runner"})
class RecoveryTest {
    @Container static final PostgreSQLContainer sql = new PostgreSQLContainer("postgres:16-alpine");
    @Container static final GenericContainer<?> broker = new GenericContainer<>("rabbitmq:4-management-alpine")
            .withEnv("RABBITMQ_DEFAULT_USER", "runner").withEnv("RABBITMQ_DEFAULT_PASS", "runner")
            .withExposedPorts(5672);
    @Container static final GenericContainer<?> cache = new GenericContainer<>("redis:7-alpine").withExposedPorts(6379);
    @Container static final GenericContainer<?> docs = new GenericContainer<>("mongo:7").withExposedPorts(27017);

    @DynamicPropertySource
    static void properties(DynamicPropertyRegistry p) {
        String secret = UUID.randomUUID().toString();
        p.add("GRID_SECRET", () -> secret);
        p.add("spring.datasource.url", sql::getJdbcUrl);
        p.add("spring.datasource.username", sql::getUsername);
        p.add("spring.datasource.password", sql::getPassword);
        p.add("spring.rabbitmq.host", broker::getHost);
        p.add("spring.rabbitmq.port", broker::getFirstMappedPort);
        p.add("spring.data.redis.host", cache::getHost);
        p.add("spring.data.redis.port", cache::getFirstMappedPort);
        p.add("spring.mongodb.uri", () -> "mongodb://" + docs.getHost() + ":" + docs.getFirstMappedPort() + "/taskgrid");
    }

    @Autowired JdbcTemplate db;
    @Autowired Dispatch dispatch;
    @Autowired Engine engine;
    @Autowired RabbitTemplate rabbit;
    @Autowired MongoTemplate mongo;
    @Autowired StringRedisTemplate redis;

    private Message delivery(UUID run) {
        Message message = rabbit.receive(Dispatch.READY, 10000);
        assertNotNull(message);
        assertEquals(run.toString(), message.getMessageProperties().getCorrelationId());
        assertEquals(8, message.getMessageProperties().getPriority());
        return message;
    }

    @Test void lostWorkerIsRetriedAndFencedAndFinalFailureGoesToDeadQueue() throws Exception {
        var worker = new Dispatch.Worker(dispatch, redis);
        worker.heartbeat();
        var keys = redis.keys("taskgrid:worker:*");
        assertEquals(1, keys.size());
        assertTrue(redis.getExpire(keys.iterator().next()) > 0);

        UUID account = UUID.randomUUID(), org = UUID.randomUUID(), space = UUID.randomUUID(), flow = UUID.randomUUID();
        String definition = """
                {"nodes":[{"id":"slow","type":"DELAY","config":{"ms":1500,"priority":8}}],"edges":[]}
                """;
        db.update("insert into users values(?, 'runner@example.org','unused')", account);
        db.update("insert into organizations values(?,?,'team')", org, account);
        db.update("insert into workspaces values(?,?,'test')", space, org);
        db.update("insert into workflows(id, workspace, name, definition, version, hook, deleted) values(?,?,'test',?,1,?,false)",
                flow, space, definition, UUID.randomUUID());
        UUID run = engine.start(space, flow, definition, "{}");
        Message first = delivery(run);
        var lost = Thread.startVirtualThread(() -> worker.receive(first));
        await().atMost(Duration.ofSeconds(5)).until(() -> "RUNNING".equals(
                db.queryForObject("select status from tasks where run_id=?", String.class, run)));
        lost.interrupt();
        lost.join(5000);
        assertFalse(lost.isAlive());
        // Advance the abandoned lease deadline without sleeping for 30 seconds.
        assertEquals(1, db.update("update tasks set lease_until=now()-interval '1 second' where run_id=? and status='RUNNING'",run));
        worker.receive(delivery(run));
        worker.receive(first);
        assertEquals("SUCCEEDED", engine.detail(space, run).get("status"));
        assertEquals(2, db.queryForObject("select attempts from tasks where run_id=?",Integer.class,run));
        assertEquals(1, mongo.getCollection("payloads").countDocuments(new Document("_id",run + ":slow")));

        UUID exhausted = engine.start(space, flow, definition, "{}");
        delivery(exhausted);
        db.update("update runs set status='RUNNING' where id=?", exhausted);
        db.update("""
                update tasks set status='RUNNING', attempts=3, lease=gen_random_uuid(),
                lease_until=now()-interval '1 second' where run_id=?
                """, exhausted);
        var dead = rabbit.receive(Dispatch.DEAD, 5000);
        assertNotNull(dead);
        assertEquals(exhausted.toString(), dead.getMessageProperties().getCorrelationId());
        assertEquals("FAILED", engine.detail(space, exhausted).get("status"));
    }
}
