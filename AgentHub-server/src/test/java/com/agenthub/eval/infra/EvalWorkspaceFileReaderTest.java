package com.agenthub.eval.infra;

import com.agenthub.eval.domain.model.EvalArtifact;
import com.agenthub.runtime.domain.model.WorkspaceManifestEntry;
import com.agenthub.runtime.domain.repository.WorkspaceManifestRepository;
import org.junit.jupiter.api.Test;

import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

/**
 * 评测从工作区清单读取留下的产物文件。所属域：eval。
 * 不连库、不起服务。
 */
class EvalWorkspaceFileReaderTest {

    /**
     * 当前有效文件写入名字和类型；清单失败时留空，不编造文件。
     */
    @Test
    void fillReadsActiveFilesAndLeavesEmptyOnFailure() {
        WorkspaceManifestRepository manifests = mock(WorkspaceManifestRepository.class);
        WorkspaceManifestEntry row = new WorkspaceManifestEntry();
        row.setLogicalPath("out/game.html");
        when(manifests.activeBySession("trial-42")).thenReturn(List.of(row));

        EvalWorkspaceFileReader reader = new EvalWorkspaceFileReader(manifests);
        EvalArtifact artifact = new EvalArtifact();
        reader.fill(artifact, "42");
        assertEquals(1, artifact.getFiles().size());
        assertEquals("game.html", artifact.getFiles().get(0).getName());
        assertEquals("html", artifact.getFiles().get(0).getType());

        when(manifests.activeBySession("trial-42")).thenThrow(new RuntimeException("manifest down"));
        EvalArtifact empty = new EvalArtifact();
        reader.fill(empty, "42");
        assertTrue(empty.getFiles() == null || empty.getFiles().isEmpty());
    }
}
