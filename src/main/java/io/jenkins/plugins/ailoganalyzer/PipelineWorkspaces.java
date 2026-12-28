package io.jenkins.plugins.ailoganalyzer;

import hudson.FilePath;
import hudson.model.Run;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import org.jenkinsci.plugins.workflow.actions.WorkspaceAction;
import org.jenkinsci.plugins.workflow.flow.FlowExecution;
import org.jenkinsci.plugins.workflow.flow.FlowExecutionOwner;
import org.jenkinsci.plugins.workflow.graph.FlowNode;
import org.jenkinsci.plugins.workflow.graphanalysis.DepthFirstScanner;

/** Finds the workspaces of a Pipeline build. This class loads only if the optional Pipeline: API plugin is there. */
final class PipelineWorkspaces {

    private PipelineWorkspaces() {}

    /** Every workspace that a step used, by agent and path. The value is null if the agent is not connected. */
    static Map<String, FilePath> of(Run<?, ?> run) {
        Map<String, FilePath> workspaces = new LinkedHashMap<>();
        FlowExecutionOwner owner =
                run instanceof FlowExecutionOwner.Executable executable ? executable.asFlowExecutionOwner() : null;
        FlowExecution execution = owner == null ? null : owner.getOrNull();
        List<FlowNode> nodes = execution == null ? List.of() : new DepthFirstScanner().allNodes(execution);
        for (FlowNode node : nodes) {
            WorkspaceAction action = node.getPersistentAction(WorkspaceAction.class);
            if (action != null) {
                String agent = action.getNode().isEmpty() ? "the built-in node" : "agent " + action.getNode();
                workspaces.put(action.getPath() + " on " + agent, action.getWorkspace());
            }
        }
        return workspaces;
    }
}
