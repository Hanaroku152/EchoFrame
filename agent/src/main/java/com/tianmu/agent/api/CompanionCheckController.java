package com.tianmu.agent.api;

import com.tianmu.agent.application.CompanionCheckService;
import org.springframework.boot.autoconfigure.condition.ConditionalOnProperty;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@Profile("business & deepseek")
@ConditionalOnProperty(name="companion.enabled",havingValue="true")
@RequestMapping("/api/agent/companion/{id}")
public record CompanionCheckController(CompanionCheckService service) {
    @PostMapping("/create")
    public UUID create(@PathVariable UUID id, @RequestBody CompanionCheckService.Create input,
                       @RequestHeader("Authorization") String auth) {
        return service.create(id,input,auth);
    }

    @PostMapping("/objective")
    public Map<String, Long> editObjective(@PathVariable UUID id, @RequestBody CompanionCheckService.Edit input,
                                           @RequestHeader("Authorization") String auth) {
        return Map.of("version", service.editObjective(id, input, auth));
    }

    @GetMapping("/schedule")
    public Map<String,String> schedule(@PathVariable UUID id,@RequestParam long version,
                                       @RequestHeader("Authorization") String auth) {
        return Map.of("state",service.automatic(id,version,auth,null));
    }

    @PostMapping("/schedule")
    public Map<String,String> schedule(@PathVariable UUID id,@RequestParam long version,
                                       @RequestParam boolean enabled,@RequestHeader("Authorization") String auth) {
        return Map.of("state",service.automatic(id,version,auth,enabled));
    }

    @PostMapping(value="/inbox",params="timeline")
    public Object timeline(@PathVariable UUID id,@RequestParam long version,
                           @RequestParam(defaultValue="") String before,@RequestHeader("Authorization") String auth) {
        return service.timeline(id,version,auth,before);
    }

    @PostMapping("/inbox")
    public Object inbox(@PathVariable UUID id,@RequestParam long version,@RequestHeader("Authorization") String auth) {
        return service.inbox(id,version,auth);
    }

    @PostMapping("/inbox/{finding}")
    public void respond(@PathVariable UUID id,@PathVariable UUID finding,@RequestParam long version,
                        @RequestParam(required=false) String response,
                        @RequestParam(defaultValue="0") long seen,@RequestHeader("Authorization") String auth) {
        service.respond(id,version,auth,finding,response,seen);
    }

    @PostMapping("/inbox/{finding}/runs")
    public Map<String,UUID> handle(@PathVariable UUID id,@PathVariable UUID finding,@RequestParam long version,
                                  @RequestParam CompanionCheckService.Action action,@RequestParam UUID request,
                                  @RequestBody(required=false) CompanionCheckService.Reply reply,
                                  @RequestHeader("Authorization") String auth) {
        return Map.of("runId",service.handle(id,version,auth,finding,action,request,reply));
    }

    @PostMapping("/inbox/{finding}/followup")
    public Object followup(@PathVariable UUID id,@PathVariable UUID finding,@RequestParam long version,
                           @RequestHeader("Authorization") String auth,
                           @RequestBody(required=false) CompanionCheckService.Plan plan) {
        return service.followup(id,version,finding,auth,plan);
    }

    public record Note(String text) {}
    @PostMapping("/inbox/{finding}/note")
    public void note(@PathVariable UUID id,@PathVariable UUID finding,@RequestParam long version,
                     @RequestHeader("Authorization") String auth,@RequestBody Note note) {
        service.note(id,version,auth,finding,note.text());
    }

    @PostMapping("/checks")
    public void check(@PathVariable UUID id, @RequestParam long version, @RequestParam UUID request,
                      @RequestHeader("Authorization") String auth) {
        service.check(id,version,request,auth);
    }

    @GetMapping
    public Map<String,Object> summary(@PathVariable UUID id,@RequestParam long version,
                                      @RequestHeader("Authorization") String auth) {
        return service.summary(id,version,auth);
    }

    @PostMapping("/evidence/{finding}")
    public Object evidence(@PathVariable UUID id,@PathVariable UUID finding,
            @RequestParam long version,@RequestHeader("Authorization") String auth) {
        return service.evidence(id,finding,version,auth);
    }
}
