package com.orion.ingestion.fixes;

import org.junit.jupiter.api.Test;

import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

class SourceLocatorHeuristicTest {

    @Test
    void docstringsAndCommentsAreNotCode() {
        List<String> py = List.of(
                "\"\"\"WealthOS Apache Airflow Pipeline: loads workload data",
                "more prose about the workload",
                "\"\"\"",
                "import os",
                "# workload comment",
                "x = 1");
        assertThat(SourceLocator.codeLines(py)).containsExactly(false, false, false, true, false, true);
    }

    @Test
    void blockCommentsAndLineCommentsAreSkipped() {
        List<String> java = List.of("/**", " * workload", " */", "int x = 0;", "// workload");
        assertThat(SourceLocator.codeLines(java)).containsExactly(false, false, false, true, false);
    }
}
