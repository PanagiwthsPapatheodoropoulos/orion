package com.orion.ingestion.fixes;

import java.util.List;

public final class FixDtos {
    private FixDtos() {}

    /** "traced" = followed from the failing request through handler and calls; why/callPath explain how. loopLine 0 = not in a loop. */
    public record SourceSnippet(String file, int startLine, int endLine, int focusLine, String language,
                                String code, String match, String why, List<String> callPath, int loopLine) {}

    public record SourceContext(boolean projectFound, String project, String note, List<SourceSnippet> snippets,
                                boolean deterministicAvailable) {
        public SourceContext(boolean projectFound, String project, String note, List<SourceSnippet> snippets) {
            this(projectFound, project, note, snippets, false);
        }
    }

    /** oldText empty = create a new file. */
    public record FileEdit(String path, String oldText, String newText) {}

    /** verdict: CONFIRMED | UNSURE | REJECTED | UNVERIFIED (the review request itself failed). */
    public record Verification(String verdict, double confidence, List<String> notes, List<String> filesChecked) {}

    public record PatchProposal(String id, Long findingId, String title, String rationale, String source,
                                String projectPath, List<FileEdit> edits, List<String> warnings, String createdAt,
                                boolean suggestionOnly, Verification verification) {}

    public record ApplyResult(String proposalId, List<String> changedFiles, List<String> createdFiles, String backupDir) {}

    public record FixConfig(boolean aiEnabled, boolean applyEnabled, String aiProvider, String aiModel, boolean aiVerify) {}
}
