package com.orion.ingestion.connect;

import java.util.List;

public final class ConnectDtos {
    private ConnectDtos() {}

    public record ServiceInfo(String name, String image, String runtime, boolean instrumentable,
                              boolean protectedService, boolean collision) {}

    public record ComposeInfo(String file, String project, List<ServiceInfo> services) {}

    public record ScanRequest(String path) {}

    public record ScanResponse(String hostPath, List<ComposeInfo> composeFiles, List<ServiceInfo> bareServices,
                               List<String> warnings) {}

    /** dryRun = true: compute and return everything, write and register nothing. A client that omits it gets false. */
    public record ApplyRequest(String path, String composeFile, List<String> services, String networkMode,
                               boolean installJavaAgent, boolean dryRun) {}

    public record LaunchCommand(String service, String runtime, String powershell, String bash, String note) {}

    public record ApplyResponse(String overlayFile, boolean agentInstalled, String upPowershell, String upBash,
                                List<LaunchCommand> commands, List<String> warnings, Long projectId,
                                String overlayPreview) {}

    public record DetachRequest(String path, String composeFile) {}

    public record LocalSetupResponse(boolean agentInstalled, String installPowershell, String installBash,
                                     String undoPowershell, String undoBash, List<String> warnings) {}

    /** path is relative to the workspace root ("" = root); parent is null at the root. runtime is null when unknown. */
    public record BrowseEntry(String name, String path, boolean compose, String runtime) {}

    public record Crumb(String name, String path) {}

    /** path "@" = the "This PC" list of mounted folders. crumbs is the ready-made breadcrumb trail. */
    public record BrowseResponse(String path, String hostPath, String parent, List<BrowseEntry> entries,
                                 boolean compose, String runtime, boolean truncated, List<Crumb> crumbs) {}
}
