package com.onurkat.reclazztest.batch;

import de.hybris.platform.core.PK;
import de.hybris.platform.core.initialization.SystemSetup;
import de.hybris.platform.core.model.user.EmployeeModel;
import de.hybris.platform.core.model.user.UserGroupModel;
import de.hybris.platform.servicelayer.model.ModelService;
import de.hybris.platform.servicelayer.security.permissions.PermissionAssignment;
import de.hybris.platform.servicelayer.security.permissions.PermissionManagementService;
import de.hybris.platform.servicelayer.type.TypeService;
import de.hybris.platform.servicelayer.user.UserService;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.beans.factory.annotation.Qualifier;

import java.nio.file.Files;
import java.nio.file.Path;
import java.util.List;
import java.util.Set;

@SystemSetup(extension = "reclazztest")
public class WorkflowParticipantSetup {
    private static final List<String> TYPES = List.of("Workflow", "WorkflowAction", "WorkflowTemplate",
            "WorkflowActionTemplate", "AutomatedWorkflowActionTemplate", "WorkflowDecision");
    @Autowired @Qualifier("modelService") private ModelService models;
    @Autowired @Qualifier("userService") private UserService users;
    @Autowired @Qualifier("typeService") private TypeService types;
    @Autowired @Qualifier("permissionManagementService") private PermissionManagementService permissions;

    public static String participantUid() {
        String uid = System.getenv("RECLAZZ_WORKFLOW_FIXTURE_UID");
        return uid != null && uid.matches("reclazz-workflow-[a-f0-9]{32}") ? uid : null;
    }

    @SystemSetup(type = SystemSetup.Type.PROJECT, process = SystemSetup.Process.UPDATE, required = true)
    public void prepareDedicatedParticipant() throws java.io.IOException {
        String directory = System.getenv("RECLAZZ_WORKFLOW_FIXTURE_SETUP");
        if (directory == null) return;
        Path dir = Path.of(directory);
        String uid = java.util.Objects.requireNonNull(participantUid(), "Missing fixture UID");
        Path ids = dir.resolve("participant.ids");
        String groupUid = uid + "-participants";
        if (Files.exists(ids)) {
            List<String> recorded = Files.readAllLines(ids);
            EmployeeModel employee = models.get(PK.parse(recorded.get(0)));
            UserGroupModel group = models.get(PK.parse(recorded.get(1)));
            if (!uid.equals(employee.getUid()) || !groupUid.equals(group.getUid())) {
                throw new IllegalStateException("Fixture ownership changed");
            }
            if (!Files.exists(dir.resolve("cleanup"))) return;
            for (String type : TYPES) permissions.removeTypePermissionsForPrincipal(types.getComposedTypeForCode(type), group);
            models.remove(employee);
            models.remove(group);
            Files.writeString(dir.resolve("participant.removed"), "2");
            return;
        }
        if (Files.exists(dir.resolve("cleanup")) || users.isUserExisting(uid)) throw new IllegalStateException("Fixture conflict");
        UserGroupModel group = models.create(UserGroupModel.class);
        group.setUid(groupUid);
        models.save(group);
        EmployeeModel employee = models.create(EmployeeModel.class);
        employee.setUid(uid);
        employee.setName("Workflow fixture participant");
        employee.setGroups(Set.of(group));
        models.save(employee);
        users.setPassword(uid, Files.readString(dir.resolve("password")));
        for (String type : TYPES) {
            permissions.addTypePermission(types.getComposedTypeForCode(type),
                    new PermissionAssignment("read", group), new PermissionAssignment("change", group));
        }
        Files.write(ids, List.of(employee.getPk().toString(), group.getPk().toString()));
    }
}
