package com.onurkat.reclazztest.controllers;

import de.hybris.platform.task.TaskConditionModel;
import de.hybris.platform.task.TaskModel;
import de.hybris.platform.task.TaskService;
import jakarta.servlet.http.HttpServletRequest;
import java.nio.charset.StandardCharsets;
import java.security.MessageDigest;
import org.springframework.http.HttpStatus;
import org.springframework.web.server.ResponseStatusException;
import de.hybris.platform.core.PK;
import de.hybris.platform.core.model.ItemModel;
import de.hybris.platform.core.model.user.TitleModel;
import de.hybris.platform.servicelayer.model.ModelService;
import de.hybris.platform.servicelayer.exceptions.ModelLoadingException;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.*;
import java.util.*;

@RestController
@RequestMapping("/test/batch/task-study")
public class TaskStudyController {
    @Autowired @Qualifier("modelService") private ModelService models;
    @Autowired @Qualifier("taskService") private TaskService tasks;
    private static final class Run {
        PK marker, task, condition;
        boolean released, retryDelay;
    }
    private final Map<String, Run> runs = new HashMap<>();

    private String activeRun;

    @ModelAttribute
    public void verifyFixtureAccess(HttpServletRequest request) {
        String expected = System.getenv("RECLAZZ_TASK_FIXTURE_TOKEN");
        String supplied = request.getHeader("X-Task-Fixture");
        if (!request.isSecure() || expected == null || !expected.matches("[a-f0-9]{64}")
                || supplied == null || !MessageDigest.isEqual(expected.getBytes(StandardCharsets.US_ASCII),
                supplied.getBytes(StandardCharsets.US_ASCII))) {
            throw new ResponseStatusException(HttpStatus.FORBIDDEN);
        }
    }

    @PostMapping("/begin")
    public synchronized Map<String,String> begin() {
        if (activeRun != null) throw new ResponseStatusException(HttpStatus.CONFLICT);
        activeRun = UUID.randomUUID().toString();
        return Map.of("run", activeRun);
    }

    private void requireRun(String run) {
        if (!run.equals(activeRun)) throw new ResponseStatusException(HttpStatus.NOT_FOUND);
    }

    @PostMapping("/schedule")
    public synchronized Map<String,Object> schedule(@RequestParam("run") String runId, @RequestParam("mode") String mode) {
        requireRun(runId);
        if (!Set.of("held","new","control","retry-delay").contains(mode) || runs.size() >= 16 || !tasks.getEngine().isRunning())
            throw new IllegalStateException("Fixture or engine unavailable");
        String id = "reclazz-task-study-" + UUID.randomUUID();
        Run run = new Run();
        run.retryDelay = mode.equals("retry-delay");
        runs.put(id,run);
        TitleModel marker = models.create(TitleModel.class);
        marker.setCode(id);
        marker.setName("pending", Locale.ENGLISH);
        try { models.save(marker); }
        finally { run.marker = marker.getPk(); }
        TaskModel task = models.create(TaskModel.class);
        task.setContextItem(marker);
        String runner = mode.equals("control") ? "reclazzTaskControlProbe" : "reclazzTaskChoiceProbe";
        task.setRunnerBean(run.retryDelay ? "reclazzTaskRetryDelayProbe" : runner);
        TaskConditionModel condition = null;
        if (mode.equals("held")) {
            condition = models.create(TaskConditionModel.class);
            condition.setUniqueID(id);
            task.setConditions(Set.of(condition));
        }
        try {
            tasks.scheduleTask(task);
        } finally {
            run.task = task.getPk();
            if (condition != null) run.condition = condition.getPk();
        }
        Objects.requireNonNull(run.task);
        if (condition == null) tasks.getEngine().triggerRepoll(null, null);
        else Objects.requireNonNull(run.condition);
        return read(runId, id);
    }

    private boolean exists(PK pk) {
        if (pk == null) return false;
        try { ItemModel item = models.get(pk); models.refresh(item); return true; }
        catch (ModelLoadingException gone) { return false; }
    }

    @GetMapping("/read")
    public synchronized Map<String,Object> read(@RequestParam("run") String runId, @RequestParam("id") String id) {
        requireRun(runId);
        Run run = Objects.requireNonNull(runs.get(id));
        TitleModel marker = models.get(run.marker);
        models.refresh(marker);
        if (!id.equals(marker.getCode())) throw new IllegalStateException("Marker identity changed");
        var result = new LinkedHashMap<String,Object>(Map.of("id",id, "task",run.task.toString(), "marker",run.marker.toString(),
                "condition",run.condition == null ? "" : run.condition.toString(),
                "present",exists(run.task), "conditionPresent",exists(run.condition),
                "jvmStart",java.lang.management.ManagementFactory.getRuntimeMXBean().getStartTime(),
                "value",marker.getName(Locale.ENGLISH)));
        if (run.retryDelay && Boolean.TRUE.equals(result.get("present"))) {
            try {
                TaskModel task = models.get(run.task);
                models.refresh(task);
                result.put("retry", task.getRetry());
                result.put("due", task.getExecutionTimeMillis());
                result.put("observedAt", System.currentTimeMillis());
            } catch (ModelLoadingException completed) {
                result.put("present", false);
            }
        }
        return result;
    }

    @PostMapping("/release")
    public synchronized Map<String,Object> release(@RequestParam("run") String runId, @RequestParam("id") String id) {
        requireRun(runId);
        Run run = Objects.requireNonNull(runs.get(id));
        if (run.released || !exists(run.condition) || !exists(run.task)) throw new IllegalStateException("Not held");
        tasks.triggerEvent(id);
        run.released = true;
        tasks.getEngine().triggerRepoll(null, null);
        return read(runId, id);
    }

    private boolean retryStillRunning(Run run) {
        if (!run.retryDelay || run.task == null) return false;
        try {
            TaskModel task = models.get(run.task);
            models.refresh(task);
            return !Boolean.TRUE.equals(task.getFailed());
        } catch (ModelLoadingException completed) {
            return false;
        }
    }

    @PostMapping("/cleanup")
    public synchronized Map<String,Integer> cleanup(@RequestParam("run") String runId) {
        requireRun(runId);
        if (runs.values().stream().anyMatch(this::retryStillRunning)) {
            throw new ResponseStatusException(HttpStatus.CONFLICT, "Waiting for owned retry tasks");
        }
        Set<PK> recorded = new LinkedHashSet<>();
        for (Run run : runs.values()) {
            for (PK pk : new PK[]{run.task,run.condition,run.marker}) {
                if (pk == null) continue;
                recorded.add(pk);
                if (exists(pk)) models.remove(pk);
            }
        }
        for (PK pk : recorded) if (exists(pk)) throw new IllegalStateException("Owned item remained");
        runs.clear();
        activeRun = null;
        return Map.of("verifiedRemoved",recorded.size());
    }
}
