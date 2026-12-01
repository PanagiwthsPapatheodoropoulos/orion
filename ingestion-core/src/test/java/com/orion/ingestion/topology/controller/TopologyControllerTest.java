package com.orion.ingestion.topology.controller;

import com.orion.ingestion.topology.service.TopologyGraphService;
import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.autoconfigure.web.servlet.AutoConfigureMockMvc;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.security.test.context.support.WithMockUser;
import org.springframework.test.context.ActiveProfiles;
import org.springframework.test.web.servlet.MockMvc;

import java.util.Map;
import java.util.Set;

import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.jsonPath;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;
import java.util.List;

@SpringBootTest
@AutoConfigureMockMvc
@ActiveProfiles("test")
class TopologyControllerTest {

    @Autowired private MockMvc mockMvc;
    @MockitoBean private TopologyGraphService topologyService;

    @Test
    @WithMockUser
    void shouldReturnLiveTopology() throws Exception {
        when(topologyService.getLiveTopology()).thenReturn(Map.of(
                "nodes", Set.of("checkout-api", "payment-service"),
                "edges", List.of(Map.of("source", "checkout-api", "target", "payment-service"))
        ));

        mockMvc.perform(get("/api/topology"))
                .andExpect(status().isOk())
                .andExpect(jsonPath("$.nodes").isArray());
    }
}
