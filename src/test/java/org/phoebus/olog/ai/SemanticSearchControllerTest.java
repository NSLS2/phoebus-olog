package org.phoebus.olog.ai;

import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpHeaders;
import org.springframework.http.MediaType;
import org.springframework.security.authentication.UsernamePasswordAuthenticationToken;
import org.springframework.test.web.servlet.MockMvc;
import org.springframework.test.web.servlet.setup.MockMvcBuilders;

import java.time.Clock;
import java.util.List;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;
import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.post;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.header;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

/**
 * The controller on its own (no application context): the per-user rate limit answers 429 with
 * Retry-After and does not reach the AI service.
 */
class SemanticSearchControllerTest {

    private static final String QUESTION = "{\"query\":\"fill pattern alarm\"}";

    private final SemanticSearchService service = mock(SemanticSearchService.class);
    private MockMvc mvc;

    @BeforeEach
    void setUp() {
        AiRateLimiter limiter = new AiRateLimiter(1, 1, Clock.systemUTC());
        mvc = MockMvcBuilders.standaloneSetup(new SemanticSearchController(service, limiter)).build();
        when(service.search(any())).thenReturn(new SimpleSearchResponse(List.of()));
        when(service.analyze(any())).thenReturn(new AnalysisResponse("", List.of()));
    }

    @Test
    void searchesForTheUserThenAnswers429OverTheLimit() throws Exception {
        mvc.perform(search("alice")).andExpect(status().isOk());

        mvc.perform(search("alice"))
                .andExpect(status().isTooManyRequests())
                .andExpect(header().exists(HttpHeaders.RETRY_AFTER));

        verify(service, times(1)).search(any());
    }

    @Test
    void anotherUserHasItsOwnLimit() throws Exception {
        mvc.perform(search("alice")).andExpect(status().isOk());

        mvc.perform(search("bob")).andExpect(status().isOk());

        verify(service, times(2)).search(any());
    }

    @Test
    void analysisHasItsOwnLimit() throws Exception {
        mvc.perform(search("alice")).andExpect(status().isOk());
        mvc.perform(analyze("alice")).andExpect(status().isOk());

        mvc.perform(analyze("alice")).andExpect(status().isTooManyRequests());

        verify(service, times(1)).analyze(any());
    }

    @Test
    void aRefusedRequestDoesNotReachTheService() throws Exception {
        mvc.perform(analyze("alice")).andExpect(status().isOk());
        mvc.perform(analyze("alice")).andExpect(status().isTooManyRequests());

        verify(service, times(1)).analyze(any());
        verify(service, never()).search(any());
    }

    @Test
    void aQuestionIsLoggedOnOneLineAndCutToLength() {
        assertEquals("first_[SEARCH] user=bob query: x", SemanticSearchController.loggable("first\n[SEARCH] user=bob query: x"));
        assertEquals("tab_cr_", SemanticSearchController.loggable("tab\tcr\r"));
        String longQuery = "q".repeat(600);
        assertEquals("q".repeat(500) + "... (600 characters)", SemanticSearchController.loggable(longQuery));
        assertEquals("null", SemanticSearchController.loggable(null));
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder search(String user) {
        return post("/Olog/ai/search/semantic").principal(signedIn(user))
                .contentType(MediaType.APPLICATION_JSON).content(QUESTION);
    }

    private static org.springframework.test.web.servlet.request.MockHttpServletRequestBuilder analyze(String user) {
        return post("/Olog/ai/search/analyze").principal(signedIn(user))
                .contentType(MediaType.APPLICATION_JSON).content("{\"query\":\"q\",\"hits\":[]}");
    }

    private static UsernamePasswordAuthenticationToken signedIn(String user) {
        return UsernamePasswordAuthenticationToken.authenticated(user, "n/a", List.of());
    }
}
