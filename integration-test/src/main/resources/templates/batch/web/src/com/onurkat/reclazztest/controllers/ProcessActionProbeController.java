package com.onurkat.reclazztest.controllers;

import de.hybris.platform.core.model.ItemModel;
import de.hybris.platform.processengine.BusinessProcessService;
import de.hybris.platform.processengine.model.BusinessProcessModel;
import de.hybris.platform.servicelayer.model.ModelService;
import de.hybris.platform.servicelayer.search.FlexibleSearchQuery;
import de.hybris.platform.servicelayer.search.FlexibleSearchService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.web.bind.annotation.*;
import java.util.*;
import java.util.concurrent.TimeUnit;

/** Nonce-owned native process operations; never invokes an action directly. */
@RestController
@RequestMapping("/test/batch/process-{kind:action|decision}")
public class ProcessActionProbeController {
    private String definition(String kind) {
        return switch (kind) {
            case "action" -> "reclazz-process-action";
            case "decision" -> "reclazz-process-decision";
            default -> throw new IllegalArgumentException("Invalid fixture");
        };
    }
    @Autowired private BusinessProcessService businessProcessService;
    @Autowired private ModelService modelService;
    @Autowired private FlexibleSearchService searchService;

    private String code(String kind, String nonce) {
        if (!nonce.matches("[a-z0-9-]{1,60}")) throw new IllegalArgumentException("Invalid owned nonce");
        if ("decision".equals(kind) && !nonce.matches("[a-f0-9]{32}")) throw new IllegalArgumentException("Invalid decision nonce");
        return "reclazz-" + kind + "-" + nonce;
    }
    private BusinessProcessModel owned(String kind, String nonce) {
        BusinessProcessModel p = businessProcessService.getProcess(code(kind, nonce));
        modelService.refresh(p);
        if (!definition(kind).equals(p.getProcessDefinitionName())) throw new IllegalStateException("Owned definition mismatch");
        return p;
    }
    private long remaining(String code) {
        var q = new FlexibleSearchQuery("SELECT COUNT({pk}) FROM {BusinessProcess} WHERE {code}=?code");
        q.addQueryParameter("code", code); q.setDisableSearchRestrictions(true); q.setResultClassList(List.of(Long.class));
        return ((Number) searchService.search(q).getResult().get(0)).longValue();
    }
    private boolean terminal(BusinessProcessModel p) {
        return Set.of("SUCCEEDED", "FAILED", "ERROR").contains(String.valueOf(p.getState()));
    }
    @PostMapping("/start")
    public Map<String, Object> start(@PathVariable("kind") String kind, @RequestParam("nonce") String nonce) {
        if (remaining(code(kind, nonce)) != 0) throw new IllegalStateException("Owned nonce already exists");
        BusinessProcessModel p = businessProcessService.createProcess(code(kind, nonce), definition(kind));
        businessProcessService.startProcess(p);
        return read(kind, nonce);
    }
    @GetMapping("/read")
    public Map<String, Object> read(@PathVariable("kind") String kind, @RequestParam("nonce") String nonce) {
        var p = owned(kind, nonce);
        var rows = p.getContextParameters().stream().filter(v -> "reclazzActionResult".equals(v.getName())).toList();
        if (rows.size() > 1) throw new IllegalStateException("Duplicate owned action result");
        return Map.of("nonce", nonce, "code", p.getCode(), "pk", p.getPk().toString(),
            "jvmStart", java.lang.management.ManagementFactory.getRuntimeMXBean().getStartTime(),
            "definition", p.getProcessDefinitionName(), "version", String.valueOf(p.getProcessDefinitionVersion()), "state", String.valueOf(p.getState()),
            "actions", p.getCurrentTasks().stream().map(t -> t.getAction()).toList(),
            "result", rows.isEmpty() ? "" : String.valueOf(rows.get(0).getValue()));
    }
    @PostMapping("/release")
    public Map<String, Object> release(@PathVariable("kind") String kind, @RequestParam("nonce") String nonce) {
        businessProcessService.triggerEvent(owned(kind, nonce), "reclazzActionContinue");
        return Map.of("nonce", nonce, "released", true);
    }
    @PostMapping("/finish")
    public Map<String, Object> finish(@PathVariable("kind") String kind, @RequestParam("nonce") String nonce) {
        if (!"decision".equals(kind)) throw new IllegalArgumentException("Decision fixture required");
        var p = owned(kind, nonce);
        var tasks = p.getCurrentTasks();
        if (tasks.size() != 1 || !Set.of("okReached", "nokReached").contains(tasks.iterator().next().getAction())) {
            throw new IllegalStateException("Expected selected decision node");
        }
        businessProcessService.triggerEvent(p, "reclazzDecisionFinish");
        return Map.of("nonce", nonce, "released", true);
    }

    @PostMapping("/cleanup")
    public Map<String, Object> cleanup(@PathVariable("kind") String kind, @RequestParam("nonce") String nonce) throws InterruptedException {
        if (remaining(code(kind, nonce)) == 0) return Map.of("nonce", nonce, "ownedRemaining", 0L);
        var p = owned(kind, nonce);
        var children = new ArrayList<ItemModel>();
        children.addAll(p.getCurrentTasks()); children.addAll(p.getTaskLogs()); children.addAll(p.getContextParameters());
        if (!terminal(p)) {
            businessProcessService.restartProcess(p, "cleanup");
            long deadline = System.nanoTime() + TimeUnit.SECONDS.toNanos(25);
            do {
                modelService.refresh(p);
                if (terminal(p)) break;
                if (System.nanoTime() >= deadline) throw new IllegalStateException("Owned cleanup process not terminal");
                Thread.sleep(20);
            } while (true);
        }
        children.addAll(p.getCurrentTasks()); children.addAll(p.getTaskLogs()); children.addAll(p.getContextParameters());
        // A native restart may already have removed its old task; remove only surviving rows.
        if (!children.isEmpty()) {
            var q = new FlexibleSearchQuery("SELECT {pk} FROM {Item} WHERE {pk} IN (?owned)");
            q.addQueryParameter("owned", children.stream().map(ItemModel::getPk).distinct().toList());
            q.setDisableSearchRestrictions(true);
            modelService.removeAll(searchService.search(q).getResult());
        }
        modelService.remove(p);
        long residue = remaining(code(kind, nonce));
        if (!children.isEmpty()) {
            var q = new FlexibleSearchQuery("SELECT COUNT({pk}) FROM {Item} WHERE {pk} IN (?owned)");
            q.addQueryParameter("owned", children.stream().map(ItemModel::getPk).distinct().toList());
            q.setDisableSearchRestrictions(true); q.setResultClassList(List.of(Long.class));
            residue += ((Number) searchService.search(q).getResult().get(0)).longValue();
        }
        return Map.of("nonce", nonce, "ownedRemaining", residue);
    }
}
