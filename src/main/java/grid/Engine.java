package grid;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.springframework.beans.factory.annotation.Value;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.stereotype.Service;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.transaction.support.TransactionTemplate;
import org.slf4j.LoggerFactory;

import java.util.*;
import java.util.concurrent.*;

@Service
public class Engine {
    private final JdbcTemplate db;
    private final TransactionTemplate tx;
    private final Dispatch dispatch;
    private final Nodes nodes;
    private final ObjectMapper json;
    @Value("${GRID_MODE:all}") String mode;
    @Value("${GRID_ACTIVE_RUNS:32}") int quota;

    public Engine(JdbcTemplate db, TransactionTemplate tx, Dispatch dispatch, Nodes nodes, ObjectMapper json) {
        this.db=db;
        this.tx=tx;
        this.dispatch=dispatch;
        this.nodes=nodes;
        this.json=json;
    }

    public void validate(String definition) { Graph.parse(json,definition); }

    private Object decode(String text) {
        try { return json.readValue(text,Object.class); }
        catch (Exception e) { throw new IllegalArgumentException("Expected JSON input"); }
    }

    @Transactional
    public UUID start(UUID workspace, UUID workflow, String definition, String input) {
        var graph = Graph.parse(json,definition);
        if (input==null || input.isBlank()) input="{}";
        if (input.length()>65536) throw new IllegalArgumentException("Input too large");
        decode(input);
        db.queryForObject("select id from workspaces where id=? for update", UUID.class, workspace);
        if (db.queryForObject("select count(*) from runs where workspace=? and status in ('QUEUED','RUNNING')",Integer.class,workspace)>=quota)
            throw new IllegalArgumentException("Workspace concurrency quota reached");
        UUID run=UUID.randomUUID();
        if (db.update("""
            insert into runs(id,workspace,workflow,definition,input,status)
            select ?,workspace,id,?,?,'QUEUED' from workflows where workspace=? and id=? and not deleted
            """,run,definition,input,workspace,workflow)==0) throw new IllegalArgumentException("Unknown workflow");
        int i=0;
        for (var n:graph.order()) {
            boolean ready=graph.incoming().get(n.id()).isEmpty();
            db.update("""
                insert into tasks(run_id,node,position,priority,status,ready_at,publish_at)
                values(?,?,?,?,?,clock_timestamp(),clock_timestamp())
                """,run,n.id(),i++,n.priority(),ready?"READY":"WAITING");
        }
        return run;
    }

    @Transactional
    public void cancel(UUID workspace, UUID run) {
        if (db.update("""
            update runs set status='CANCELLED',finished_at=clock_timestamp()
            where id=? and workspace=? and status in ('QUEUED','RUNNING')
            """,run,workspace)==0) throw new IllegalArgumentException("No active run");
        cancelPending(run);
    }

    private void cancelPending(UUID run) {
        db.update("""
            update tasks set status='CANCELLED',lease=null,lease_until=null,finished_at=clock_timestamp()
            where run_id=? and status in ('WAITING','READY','RUNNING')
            """,run);
    }

    public Map<String,Object> detail(UUID workspace,UUID run) {
        var rows=db.queryForList("select id,status from runs where id=? and workspace=?",run,workspace);
        if (rows.isEmpty()) throw new org.springframework.web.server.ResponseStatusException(org.springframework.http.HttpStatus.NOT_FOUND);
        var tasks=db.queryForList("""
            select node as id,status,output,error,attempts,
              case when started_at>=ready_at then extract(epoch from started_at-ready_at)*1000 end as "queueMs"
            from tasks where run_id=? order by position
            """,run);
        tasks.forEach(t -> t.computeIfPresent("output",(k,v)->decode((String)v)));
        rows.getFirst().put("tasks",tasks);
        return rows.getFirst();
    }

    @Scheduled(fixedDelay=250)
    public void tick() {
        if ("worker".equals(mode)) return;
        for (var t : db.queryForList("""
            select run_id,node,lease from tasks where status='RUNNING' and lease_until<now() limit 100
            """)) finish((UUID)t.get("run_id"),(String)t.get("node"),(UUID)t.get("lease"),null,"Worker lease expired");

        // Republish unclaimed work after broker or publisher loss. SQL claims fence duplicates.
        var ready=db.queryForList("""
            with batch as (select run_id,node from tasks where status='READY' and publish_at<=now()
             order by priority desc,publish_at limit 64 for update skip locked)
            update tasks t set publish_at=clock_timestamp()+interval '5 seconds'
            from batch b where t.run_id=b.run_id and t.node=b.node
            returning t.run_id,t.node,t.priority
            """);
        ready.sort(Comparator.comparingInt(t -> -(int)t.get("priority")));
        for (var t:ready) dispatch.send((UUID)t.get("run_id"),(String)t.get("node"),(int)t.get("priority"));
    }

    record Work(UUID workspace,Graph.Node step,Object input) {}

    // Always lock run before task. Never hold either lock over network I/O.
    private Work acquire(UUID run,String node,UUID lease) {
        var rows=db.queryForList("""
            select workspace,definition,input from runs where id=? and status in ('QUEUED','RUNNING') for update
            """,run);
        if (rows.isEmpty() || db.update("""
            update tasks set status='RUNNING',attempts=attempts+1,started_at=clock_timestamp(),
             lease=?,lease_until=clock_timestamp()+interval '30 seconds',error=null
            where run_id=? and node=? and status='READY' and ready_at<=now()
            """,lease,run,node)==0) return null;
        db.update("update runs set status='RUNNING' where id=?",run);
        var r=rows.getFirst();
        var graph=Graph.parse(json,(String)r.get("definition"));
        var step=graph.order().stream().filter(n -> n.id().equals(node)).findFirst().orElseThrow();
        Map<String,String> states=new HashMap<>();
        Map<String,Object> outputs=new LinkedHashMap<>();
        load(run,states,outputs);
        var parents=graph.active(node,states,outputs);
        Object input=decode((String)r.get("input"));
        if (parents.size()==1) input=outputs.get(parents.getFirst());
        else if (!parents.isEmpty()) {
            outputs.keySet().retainAll(parents);
            input=outputs;
        }
        return new Work((UUID)r.get("workspace"),step,input);
    }

    private void load(UUID run, Map<String,String> states, Map<String,Object> outputs) {
        for (var t:db.queryForList("select node,status,output from tasks where run_id=? order by position",run)) {
            String id=(String)t.get("node");
            states.put(id,(String)t.get("status"));
            if (t.get("output")!=null) outputs.put(id,decode((String)t.get("output")));
        }
    }

    public void claim(UUID run,String node) {
        UUID lease=UUID.randomUUID();
        var work=tx.execute(s -> acquire(run,node,lease));
        if (work==null) return;
        var task=new FutureTask<>(() -> nodes.execute(work.workspace(),run+"-"+node,
            work.step().type(),work.step().config(),work.input()));
        Thread.startVirtualThread(task);
        String output=null, error=null;
        try {
            output=json.writeValueAsString(task.get(20,TimeUnit.SECONDS));
            if (output.length()>65536) error="Output exceeds 64 KiB";
        } catch (TimeoutException e) {
            task.cancel(true);
            error="Execution timed out";
        } catch (InterruptedException e) {
            task.cancel(true);
            Thread.currentThread().interrupt();
            return; // Recovery after lease expiry.
        } catch (Exception e) {
            error=work.step().type()+" failed. Check input, credentials and provider availability.";
        }
        finish(run,node,lease,output,error);
    }

    private void finish(UUID run,String node,UUID lease,String output,String error) {
        String result=tx.execute(s -> {
            var rows=db.queryForList("select definition from runs where id=? and status='RUNNING' for update",run);
            if (rows.isEmpty()) return null;
            var attempts=db.queryForList("""
                select attempts from tasks where run_id=? and node=? and status='RUNNING' and lease=?
                """,Integer.class,run,node,lease);
            if (attempts.isEmpty()) return null;
            int attempt=attempts.getFirst();
            if (error!=null && attempt<3) {
                int delay=(1000 << (attempt-1))+ThreadLocalRandom.current().nextInt(1000);
                db.update("""
                    update tasks set status='READY',lease=null,lease_until=null,error=?,
                    ready_at=now()+?*interval '1 millisecond',publish_at=now()+?*interval '1 millisecond'
                    where run_id=? and node=?
                    """,error,delay,delay,run,node);
                return null;
            }
            db.update("""
                update tasks set status=?,lease=null,lease_until=null,output=?,error=?,finished_at=clock_timestamp()
                where run_id=? and node=?
                """,error==null?"SUCCEEDED":"FAILED",error==null?output:null,error,run,node);
            if (error!=null) {
                cancelPending(run);
                db.update("update runs set status='FAILED',finished_at=clock_timestamp() where id=?",run);
                return "FAILED";
            }
            advance(run,Graph.parse(json,(String)rows.getFirst().get("definition")));
            return "SUCCEEDED";
        });
        try {
            if ("FAILED".equals(result)) dispatch.dead(run,node,error);
            if ("SUCCEEDED".equals(result)) dispatch.archive(run,node,decode(output));
        } catch (RuntimeException e) {
            LoggerFactory.getLogger(Engine.class).warn("Secondary write failed run={} node={}",run,node);
        }
    }

    private void advance(UUID run,Graph graph) {
        Map<String,String> states=new HashMap<>();
        Map<String,Object> outputs=new HashMap<>();
        load(run,states,outputs);
        for (var n:graph.order()) {
            String id=n.id();
            if (!"WAITING".equals(states.get(id))) continue;
            if (graph.incoming().get(id).stream().anyMatch(e ->
                !Set.of("SUCCEEDED","SKIPPED").contains(states.get(e.source())))) continue;
            boolean skip=graph.active(id,states,outputs).isEmpty();
            states.put(id,skip?"SKIPPED":"READY");
            db.update("""
                update tasks set status=?,ready_at=clock_timestamp(),publish_at=clock_timestamp(),
                finished_at=case when ? then clock_timestamp() end where run_id=? and node=?
                """,states.get(id),skip,run,id);
        }
        if (states.values().stream().allMatch(s -> s.equals("SUCCEEDED") || s.equals("SKIPPED")))
            db.update("update runs set status='SUCCEEDED',finished_at=clock_timestamp() where id=?",run);
    }
}
