package ro.alacrity.kina.api;

import org.junit.jupiter.api.Test;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.test.context.SpringBootTest;
import org.springframework.boot.webmvc.test.autoconfigure.AutoConfigureMockMvc;
import org.springframework.context.annotation.Import;
import org.springframework.http.MediaType;
import org.springframework.jdbc.core.simple.JdbcClient;
import org.springframework.mock.web.MockHttpServletResponse;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;
import ro.alacrity.kina.TestcontainersConfiguration;
import ro.alacrity.kina.search.PartLookupService;
import ro.alacrity.kina.search.PartSearchService;

import static org.assertj.core.api.Assertions.assertThat;
import static org.mockito.Mockito.verifyNoInteractions;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;

/** {@code kina.audit.require-project=true} (DESIGN.md 3.9): REST and web refuse a request without a project. */
@SpringBootTest(properties = {"kina.security.mode=dev", "kina.audit.require-project=true"})
@AutoConfigureMockMvc
@Import(TestcontainersConfiguration.class)
class RequireProjectTest {

    @Autowired
    MockMvc mvc;

    @Autowired
    JdbcClient jdbc;

    @MockitoBean
    PartSearchService searchService;

    @MockitoBean
    PartLookupService lookupService;

    @Test
    void restRefusesARequestWithoutAProject() throws Exception {
        jdbc.sql("DELETE FROM query_audit").update();

        for (var request : java.util.List.of(get("/api/v1/parts/search").queryParam("q", "4k7"),
                get("/api/v1/parts/search").queryParam("q", "4k7").queryParam("project", "  "),
                post("/api/v1/parts/search/batch").contentType(MediaType.APPLICATION_JSON)
                        .content("{\"queries\":[{\"query\":\"4k7\"}]}"),
                get("/api/v1/parts/TME/X1"))) {
            MockHttpServletResponse response = mvc.perform(request).andReturn().getResponse();
            assertThat(response.getStatus()).isEqualTo(400);
            assertThat(response.getContentType()).startsWith(MediaType.APPLICATION_PROBLEM_JSON_VALUE);
            assertThat(response.getContentAsString()).contains("urn:kina:problem:validation", "project is required");
        }

        assertThat(jdbc.sql("SELECT count(*) FROM query_audit WHERE outcome = 'rejected' AND channel = 'rest'")
                .query(Long.class).single()).isEqualTo(4);
        verifyNoInteractions(searchService, lookupService);
    }

    @Test
    void theSearchTabRequiresAProject() throws Exception {
        assertThat(mvc.perform(get("/")).andReturn().getResponse().getContentAsString())
                .containsPattern("name=\"project\"[^>]*required");

        MockHttpServletResponse response = mvc.perform(get("/").queryParam("q", "4k7")).andReturn().getResponse();

        assertThat(response.getStatus()).isEqualTo(400);
        assertThat(response.getContentAsString()).contains("class=\"error\"", "project is required");
        assertThat(jdbc.sql("SELECT count(*) FROM query_audit WHERE outcome = 'rejected' AND channel = 'web'")
                .query(Long.class).single()).isEqualTo(1);
        verifyNoInteractions(searchService);
    }
}
