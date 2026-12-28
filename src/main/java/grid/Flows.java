package grid;

import java.time.*;
import java.util.*;
import java.util.concurrent.*;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.stereotype.*;
import org.springframework.scheduling.annotation.Scheduled;
import org.springframework.scheduling.support.CronExpression;
import org.springframework.web.bind.annotation.*;
import org.springframework.web.servlet.mvc.method.annotation.SseEmitter;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import com.fasterxml.jackson.databind.ObjectMapper;
import lombok.RequiredArgsConstructor;

@RestController @RequiredArgsConstructor
@RequestMapping("/api/workspaces/{w}")
class Flows {
    final Workflows store;
    final JdbcTemplate db;
    final Engine engine;
    final Access access;
    final ObjectMapper json;
    final Intelligence ai;
    record Draft(String name,String cron,Map<String,Object> definition,Integer version){}
    record View(UUID id,String name,String cron,Object definition,int version,UUID hook){}
    Object parse(String s) {
        try { return json.readValue(s,Object.class); }
        catch(Exception e){throw new IllegalArgumentException("Expected JSON");}
    }
    String encode(Object o){
        try {return json.writeValueAsString(o);}
        catch(Exception e){throw new IllegalArgumentException("Invalid JSON");}
    }
    View view(Workflow f){return new View(f.id,f.name,f.cron,parse(f.definition),f.version,f.hook);}
    Workflow get(UUID w,UUID id){
        return store.findByWorkspaceAndIdAndDeletedFalse(w,id).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
    }
    @GetMapping("/workflows")
    List<View> list(@PathVariable UUID w){
        access.require(w,"VIEWER");
        return store.findByWorkspaceAndDeletedFalseOrderByName(w).stream().map(this::view).toList();
    }
    static Instant next(String cron){
        if(cron==null)return null;
        var next=CronExpression.parse(cron).next(ZonedDateTime.now(ZoneOffset.UTC));
        if(next==null)throw new IllegalArgumentException("No future schedule");
        return next.toInstant();
    }
    @PostMapping("/workflows") @Transactional
    View create(@PathVariable UUID w,@RequestBody Draft d){return save(w,null,d);}
    @PutMapping("/workflows/{id}") @Transactional
    View save(@PathVariable UUID w,@PathVariable UUID id,@RequestBody Draft d){
        access.require(w,"EDITOR");
        if(d.name==null||d.name.isBlank()||d.name.length()>120)throw new IllegalArgumentException("Invalid name");
        Workflow f=id==null?new Workflow():get(w,id);
        if(id==null){ f.workspace=w; f.id=UUID.randomUUID(); f.hook=UUID.randomUUID(); }
        else if(d.version!=null&&!d.version.equals(f.version))throw new ResponseStatusException(HttpStatus.CONFLICT);
        f.definition=encode(d.definition);
        engine.validate(f.definition);
        f.name=d.name.strip();
        f.cron=d.cron==null||d.cron.isBlank()?null:d.cron.strip();
        f.nextAt=next(f.cron);
        f=store.saveAndFlush(f);
        db.update("insert into versions values(?,?,?,?,?) on conflict do nothing",f.id,f.version,f.name,f.cron,f.definition);
        access.audit(w,"save "+f.id);
        return view(f);
    }
    @DeleteMapping("/workflows/{id}") @Transactional
    void delete(@PathVariable UUID w,@PathVariable UUID id){
        access.require(w,"EDITOR"); get(w,id).deleted=true; access.audit(w,"delete "+id);
    }
    @GetMapping("/workflows/{id}/versions")
    List<View> versions(@PathVariable UUID w,@PathVariable UUID id){
        access.require(w,"VIEWER"); var f=get(w,id);
        return db.query("select * from versions where id=? order by version desc",(r,n)->
            new View(id,r.getString("name"),r.getString("cron"),parse(r.getString("definition")),r.getInt("version"),f.hook),id);
    }
    @PostMapping("/workflows/{id}/runs")
    Map<String,UUID> run(@PathVariable UUID w,@PathVariable UUID id,@RequestBody(required=false) Object input){
        access.require(w,"EDITOR"); var f=get(w,id);
        access.audit(w,"run "+id);
        return Map.of("id",engine.start(w,id,f.definition,input==null?"{}":encode(input)));
    }
    @GetMapping("/runs")
    List<Map<String,Object>> runs(@PathVariable UUID w){
        access.require(w,"VIEWER"); return recent(w);
    }
    List<Map<String,Object>> recent(UUID w){
        return db.queryForList("select id,workflow,status,created_at as \"createdAt\" from runs where workspace=? order by created_at desc limit 100",w);
    }
    @GetMapping("/runs/{id}")
    Map<String,Object> detail(@PathVariable UUID w,@PathVariable UUID id){
        access.require(w,"VIEWER"); return engine.detail(w,id);
    }
    @PostMapping("/runs/{id}/cancel")
    void cancel(@PathVariable UUID w,@PathVariable UUID id){
        access.require(w,"EDITOR"); engine.cancel(w,id); access.audit(w,"cancel "+id);
    }
    @PostMapping("/runs/{id}/retry")
    Map<String,UUID> retry(@PathVariable UUID w,@PathVariable UUID id){
        access.require(w,"EDITOR");
        var r=db.queryForMap("select workflow,definition,input from runs where workspace=? and id=? and status='FAILED'",w,id);
        var workflow=(UUID)r.get("workflow"); get(w,workflow);
        access.audit(w,"retry "+id);
        return Map.of("id",engine.start(w,workflow,(String)r.get("definition"),(String)r.get("input")));
    }
    @GetMapping("/events")
    SseEmitter events(@PathVariable UUID w){
        UUID actor=access.require(w,"VIEWER");
        var emitter=new SseEmitter(30000L);
        var thread=Thread.startVirtualThread(()->{
            try{
                for(int i=0;i<14;i++){
                    access.require(w,"VIEWER",actor);
                    emitter.send(recent(w)); Thread.sleep(2000);
                }
                emitter.complete();
            }catch(Exception e){emitter.completeWithError(e);}
        });
        emitter.onCompletion(thread::interrupt);
        return emitter;
    }
    @PostMapping("/ai")
    Object draft(@PathVariable UUID w,@RequestBody Map<String,String> body){
        access.require(w,"EDITOR");
        var definition=ai.draft(body.get("prompt"));
        engine.validate(definition);
        return parse(definition);
    }
    @PostMapping("/explain")
    Map<String,String> explain(@PathVariable UUID w,@RequestBody Map<String,String> body){
        access.require(w,"VIEWER");
        return Map.of("text",ai.text("Diagnose this workflow failure and suggest a fix: "+body.get("prompt")));
    }
}

@RestController @RequiredArgsConstructor
class Triggers {
    @org.springframework.beans.factory.annotation.Value("${GRID_ACTIVE_RUNS:32}") int quota;
    @org.springframework.beans.factory.annotation.Value("${GRID_MODE:all}") String mode;
    final Workflows store;
    final Access access;
    final Engine engine;
    final JdbcTemplate db;
    final ObjectMapper json;
    @PostMapping("/api/hooks/{hook}")
    Map<String,UUID> hook(@PathVariable UUID hook,@RequestHeader("X-Signature") String signature,@RequestBody String body) throws Exception {
        var f=store.findByHookAndDeletedFalse(hook).orElseThrow(()->new ResponseStatusException(HttpStatus.NOT_FOUND));
        access.verify(f.workspace,body,signature);
        json.readValue(body,Object.class);
        access.audit(f.workspace,"webhook "+f.id);
        return Map.of("id",engine.start(f.workspace,f.id,f.definition,body));
    }
    @Scheduled(fixedDelay=1000) @Transactional
    void tick(){
        if("worker".equals(mode))return;
        for(var row:db.queryForList("select * from workflows where not deleted and next_at<=now() and (select count(*) from runs where workspace=workflows.workspace and status in ('RUNNING','QUEUED'))<? order by next_at limit 1 for update skip locked",quota)){
            UUID id=(UUID)row.get("id"),w=(UUID)row.get("workspace");
            db.update("update workflows set next_at=? where id=?",java.sql.Timestamp.from(Flows.next((String)row.get("cron"))),id);
            engine.start(w,id,(String)row.get("definition"),"{}");
        }
    }
}
