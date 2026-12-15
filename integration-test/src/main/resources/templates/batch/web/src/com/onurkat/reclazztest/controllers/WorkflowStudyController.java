package com.onurkat.reclazztest.controllers;

import com.onurkat.reclazztest.batch.WorkflowParticipantSetup;
import de.hybris.platform.core.PK;
import de.hybris.platform.core.model.ItemModel;
import de.hybris.platform.core.model.user.EmployeeModel;
import de.hybris.platform.servicelayer.model.ModelService;
import de.hybris.platform.workflow.WorkflowActionService;
import de.hybris.platform.workflow.WorkflowProcessingService;
import de.hybris.platform.workflow.WorkflowService;
import de.hybris.platform.workflow.enums.WorkflowActionType;
import de.hybris.platform.workflow.model.*;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;
import org.springframework.web.bind.annotation.*;

import java.util.*;

@RestController
@RequestMapping(value = "/test/batch/workflow-study", headers = "X-Workflow-Fixture=live-test")
public class WorkflowStudyController {
    @Autowired @Qualifier("modelService") private ModelService models;
    @Autowired @Qualifier("userService") private de.hybris.platform.servicelayer.user.UserService users;
    @Autowired @Qualifier("newestWorkflowService") private WorkflowService workflows;
    @Autowired @Qualifier("workflowProcessingService") private WorkflowProcessingService processing;
    @Autowired @Qualifier("workflowActionService") private WorkflowActionService actions;
    private final List<PK> templateObjects = new ArrayList<>();
    private final Map<String, PK> runs = new HashMap<>();
    private PK templatePk;
    private PK employeePk;

    private void save(ItemModel item) {
        models.save(item);
        templateObjects.add(item.getPk());
    }

    private WorkflowActionTemplateModel action(WorkflowTemplateModel template, EmployeeModel owner,
            String code, WorkflowActionType type, String bean) {
        WorkflowActionTemplateModel action;
        if (bean == null) {
            action = models.create(WorkflowActionTemplateModel.class);
        } else {
            AutomatedWorkflowActionTemplateModel automated = models.create(AutomatedWorkflowActionTemplateModel.class);
            automated.setJobHandler(bean);
            action = automated;
        }
        action.setWorkflow(template);
        action.setPrincipalAssigned(owner);
        action.setSendEmail(false);
        action.setCode(code);
        action.setActionType(type);
        save(action);
        return action;
    }

    private void link(WorkflowActionTemplateModel source, String code, WorkflowActionTemplateModel target) {
        WorkflowDecisionTemplateModel decision = models.create(WorkflowDecisionTemplateModel.class);
        decision.setCode(code);
        decision.setActionTemplate(source);
        decision.setToTemplateActions(List.of(target));
        save(decision);
    }

    @PostMapping("/setup")
    public synchronized Map<String, Object> setup() {
        if (!templateObjects.isEmpty()) throw new IllegalStateException("Already initialized");
        String name = "reclazz-study-" + UUID.randomUUID();
        var current = users.getCurrentUser();
        if (!(current instanceof EmployeeModel owner) || !owner.getUid().equals(WorkflowParticipantSetup.participantUid())) {
            throw new IllegalStateException("Expected the authenticated fixture participant");
        }
        employeePk = owner.getPk();
        WorkflowTemplateModel template = models.create(WorkflowTemplateModel.class);
        template.setOwner(owner);
        template.setCode(name);
        save(template);
        templatePk = template.getPk();
        var gate = action(template, owner, "gate", WorkflowActionType.START, null);
        var control = action(template, owner, "control", WorkflowActionType.NORMAL, "reclazzWorkflowControlProbe");
        var choice = action(template, owner, "choice", WorkflowActionType.NORMAL, "reclazzWorkflowChoiceProbe");
        var endA = action(template, owner, "end-A", WorkflowActionType.END, null);
        var endB = action(template, owner, "end-B", WorkflowActionType.END, null);
        link(gate, "release", control);
        link(control, "stable", choice);
        link(choice, "choice-A", endA);
        link(choice, "choice-B", endB);
        models.refresh(template);
        return Map.of("actions", template.getActions().size(), "template", templatePk.toString());
    }

    @PostMapping("/start")
    public synchronized Map<String, Object> start() {
        if (templatePk == null || runs.size() >= 16) throw new IllegalStateException("Fixture unavailable");
        String id = UUID.randomUUID().toString();
        WorkflowTemplateModel template = models.get(templatePk);
        EmployeeModel owner = models.get(employeePk);
        WorkflowModel flow = workflows.createWorkflow("reclazz-study-" + id, template, List.of(), owner);
        runs.put(id, flow.getPk());
        if (!processing.startWorkflow(flow)) throw new IllegalStateException("Did not start");
        return view(id);
    }

    private WorkflowModel instance(String id) {
        PK pk = Objects.requireNonNull(runs.get(id), "Unknown fixture instance");
        WorkflowModel flow = models.get(pk);
        models.refresh(flow);
        return flow;
    }

    private WorkflowActionModel find(WorkflowModel flow, String code) {
        var action = flow.getActions().stream().filter(a -> code.equals(a.getTemplate().getCode())).findFirst().orElseThrow();
        models.refresh(action);
        return action;
    }

    private String selected(WorkflowActionModel action) {
        WorkflowDecisionModel decision = action.getSelectedDecision();
        return decision == null ? "" : decision.getCode();
    }

    @GetMapping("/read")
    public synchronized Map<String, Object> view(@RequestParam("id") String id) {
        var flow = instance(id);
        var gate = find(flow, "gate");
        return Map.of("id", id, "pk", flow.getPk().toString(), "gate", actions.isActive(gate),
                "choice", selected(find(flow, "choice")), "control", selected(find(flow, "control")),
                "jvmStart", java.lang.management.ManagementFactory.getRuntimeMXBean().getStartTime(),
                "finished", workflows.isFinished(flow));
    }

    @PostMapping("/release")
    public synchronized Map<String, Object> release(@RequestParam("id") String id) {
        var gate = find(instance(id), "gate");
        if (!actions.isActive(gate)) throw new IllegalStateException("Gate not active");
        var decision = gate.getDecisions().stream().filter(d -> "release".equals(d.getCode())).findFirst().orElseThrow();
        processing.decideAction(gate, decision);
        return view(id);
    }

    @PostMapping("/cleanup")
    public synchronized Map<String, Object> cleanup() {
        List<PK> parents = new ArrayList<>(runs.values());
        parents.addAll(templateObjects);
        for (PK pk : runs.values()) models.remove(pk);
        for (int i = templateObjects.size() - 1; i >= 0; i--) models.remove(templateObjects.get(i));
        for (PK pk : parents) {
            try { models.get(pk); }
            catch (de.hybris.platform.servicelayer.exceptions.ModelLoadingException expected) { continue; }
            throw new IllegalStateException("Fixture parent was not removed");
        }
        runs.clear();
        templateObjects.clear();
        templatePk = null;
        employeePk = null;
        return Map.of("verifiedRemoved", parents.size());
    }
}
