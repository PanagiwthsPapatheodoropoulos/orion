package com.orion.ingestion.fixes;

import java.util.List;

public final class FixDtos {
    private FixDtos() {}

    /** match: "exact" (from a stack trace) or "heuristic" (from table/route names). */
    public record SourceSnippet(String file, int startLine, int endLine, int focusLine, String language,
                                String code, String match) {}

    public record SourceContext(boolean projectFound, String project, String note, List<SourceSnippet> snippets) {}

    /** oldText empty = create a new file. */
    public record FileEdit(String path, String oldText, String newText) {}

    public record PatchProposal(String id, Long findingId, String title, String rationale, String source,
                                String projectPath, List<FileEdit> edits, List<String> warnings, String createdAt) {}

    public record ApplyResult(String proposalId, List<String> changedFiles, List<String> createdFiles, String backupDir) {}

    public record FixConfig(boolean aiEnabled, boolean applyEnabled) {}
}
