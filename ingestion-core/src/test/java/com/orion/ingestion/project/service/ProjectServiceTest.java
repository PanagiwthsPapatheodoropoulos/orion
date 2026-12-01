package com.orion.ingestion.project.service;

import com.orion.ingestion.project.dto.ProjectResponse;
import com.orion.ingestion.project.entity.ProjectEntity;
import com.orion.ingestion.project.enums.ProjectStatus;
import com.orion.ingestion.project.mapper.ProjectMapper;
import com.orion.ingestion.project.repository.ProjectRepository;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;
import org.springframework.data.redis.core.StringRedisTemplate;
import org.springframework.http.HttpStatus;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.security.core.authority.SimpleGrantedAuthority;
import org.springframework.security.core.context.SecurityContextHolder;
import org.springframework.web.server.ResponseStatusException;

import java.util.List;
import java.util.Optional;
import java.util.Set;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.when;

class ProjectServiceTest {

    private final ProjectRepository repo = mock(ProjectRepository.class);
    private final ProjectMapper mapper = mock(ProjectMapper.class);
    private final StringRedisTemplate redis = mock(StringRedisTemplate.class);
    private final ProjectService service = new ProjectService(repo, mapper, redis);

    @AfterEach
    void clearSecurity() {
        SecurityContextHolder.clearContext();
    }

    private static void authenticate(String user, String role) {
        SecurityContextHolder.getContext().setAuthentication(
                new UsernamePasswordAuthenticationToken(user, null, List.of(new SimpleGrantedAuthority(role))));
    }

    @Test
    void nonAdminSeesOnlyOwnedProjectsAndServices() {
        authenticate("alice", "ROLE_OPERATOR");
        ProjectEntity aliceApp = ProjectEntity.builder()
                .id(1L).name("alice-app").ownerUsername("alice").services("api,worker").status(ProjectStatus.ACTIVE).build();
        when(repo.findByOwnerUsername("alice")).thenReturn(List.of(aliceApp));
        when(mapper.toResponse(aliceApp)).thenReturn(
                new ProjectResponse(1L, "alice-app", "Alice App", "", null, ProjectStatus.ACTIVE, List.of("api", "worker"), null, null));

        List<ProjectResponse> list = service.getAllProjects();
        assertThat(list).hasSize(1);
        assertThat(list.getFirst().name()).isEqualTo("alice-app");

        Set<String> allowed = service.allowedServicesForCurrentUser();
        assertThat(allowed).containsExactlyInAnyOrder("alice-app", "api", "worker");
    }

    @Test
    void nonAdminCannotAccessAnotherUsersProject() {
        authenticate("alice", "ROLE_OPERATOR");
        ProjectEntity bobApp = ProjectEntity.builder()
                .id(2L).name("bob-app").ownerUsername("bob").services("billing").status(ProjectStatus.ACTIVE).build();
        when(repo.findById(2L)).thenReturn(Optional.of(bobApp));

        assertThatThrownBy(() -> service.getProjectById(2L))
                .isInstanceOf(ResponseStatusException.class)
                .satisfies(ex -> assertThat(((ResponseStatusException) ex).getStatusCode()).isEqualTo(HttpStatus.FORBIDDEN));
    }

    @Test
    void adminHasUnrestrictedProjectAndServiceAccess() {
        authenticate("admin", "ROLE_ADMIN");
        assertThat(service.allowedServicesForCurrentUser()).isNull();
    }
}
