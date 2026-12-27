package grid;

import java.util.*;
import lombok.RequiredArgsConstructor;
import org.springframework.jdbc.core.JdbcTemplate;
import org.springframework.transaction.annotation.Transactional;
import org.springframework.web.bind.annotation.*;

@RestController @RequiredArgsConstructor
class Samples {
    final Teams teams;
    final Access access;
    final Flows flows;
    final JdbcTemplate db;

    @PostMapping("/api/samples") @Transactional
    public Map<String,UUID> open(){
        UUID user=access.user();
        db.queryForObject("select id from users where id=? for update",UUID.class,user);
        var existing=db.queryForList("""
            select w.id from workspaces w join organizations o on o.id=w.organization
            where o.owner_id=? and o.name='Northstar' and w.name='Northstar · Sample'
            """,UUID.class,user);
        if(!existing.isEmpty())return Map.of("id",existing.getFirst());
        UUID w=(UUID)teams.create(user,"Northstar · Sample","Northstar").get("id");
        seed(w,"Route priority support tickets","severity","urgent","queue","Incident response","Customer care",
            List.of(Map.of("ticket","SUP-8041","account","Juniper Studio","severity","urgent","issue","Checkout unavailable"),
                    Map.of("ticket","SUP-8042","account","Atlas Bikes","severity","normal","issue","Update invoice address")));
        seed(w,"Review wholesale orders","region","EU","warehouse","Rotterdam","Portland",
            List.of(Map.of("order","PO-1843","region","EU","units",320,"sku","LAMP-02"),
                    Map.of("order","PO-1844","region","US","units",84,"sku","DESK-18")));
        seed(w,"Assign inbound leads","plan","enterprise","owner","Enterprise sales","Inside sales",
            List.of(Map.of("company","Elm & Finch","plan","enterprise","seats",240),
                    Map.of("company","Orbit Works","plan","team","seats",15)));
        seed(w,"Reconcile subscription payments","result","settled","nextStep","Issue receipt","Payment review",
            List.of(Map.of("invoice","INV-2028","amountUsd",1280,"result","settled"),
                    Map.of("invoice","INV-2031","amountUsd",99,"result","pending")));
        return Map.of("id",w);
    }
    private void seed(UUID w,String name,String key,String match,String field,String yes,String no,List<Map<String,Object>> examples){
        var graph=Map.<String,Object>of("nodes",List.of(
            Map.of("id","request","type","WEBHOOK","config",Map.of(),"x",30,"y",155),
            Map.of("id","check_"+key,"type","CONDITION","config",Map.of("field",key,"equals",match),"x",290,"y",155),
            Map.of("id","matched","type","TRANSFORM","config",Map.of("field",field,"value",yes),"x",550,"y",60),
            Map.of("id","default","type","TRANSFORM","config",Map.of("field",field,"value",no),"x",550,"y",250)),
            "edges",List.of(Map.of("source","request","target","check_"+key),
                Map.of("source","check_"+key,"target","matched","branch",true),
                Map.of("source","check_"+key,"target","default","branch",false)));
        var flow=flows.create(w,new Flows.Draft(name,null,graph,null));
        for(var example:examples)flows.run(w,flow.id(),example);
    }
}
