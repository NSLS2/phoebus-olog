package org.phoebus.olog.ai;

import org.slf4j.Logger;
import org.slf4j.LoggerFactory;
import org.springframework.security.core.Authentication;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

/**
 * AI search and analysis. Every Olog user reaches the AI gateway with the one identity of the
 * service, so each request is logged with the signed-in user, and counted against that user's
 * rate limit ({@link AiRateLimiter}). Both endpoints are POST, which needs a signed-in user.
 */
@RestController
@RequestMapping("/Olog/ai/search")
public class SemanticSearchController {

    private static final Logger logger = LoggerFactory.getLogger(SemanticSearchController.class);
    private static final int LOGGED_QUERY_LENGTH = 500;

    private final SemanticSearchService searchService;
    private final AiRateLimiter rateLimiter;

    public SemanticSearchController(SemanticSearchService searchService, AiRateLimiter rateLimiter) {
        this.searchService = searchService;
        this.rateLimiter = rateLimiter;
    }

    @PostMapping("/semantic")
    public SimpleSearchResponse semanticSearch(@RequestBody SearchQueryRequest request,
                                               Authentication authentication) {
        String user = userName(authentication);
        limit(user, AiRateLimiter.Action.SEARCH);
        long start = System.currentTimeMillis();
        logger.info("[SEARCH] user={} query: {}", user, loggable(request.getQuery()));
        logger.info("[SEARCH] user={} UI filters: logbooks={}, tags={}, dateRange={} to {}",
            user, request.getLogbooks(), request.getTags(),
            request.getCreatedDateFrom() != null ? request.getCreatedDateFrom() : "any",
            request.getCreatedDateTo() != null ? request.getCreatedDateTo() : "any");

        SimpleSearchResponse response;
        try {
            response = searchService.search(request);
        } catch (RuntimeException e) {
            logger.warn("[SEARCH] user={} failed after {}s: {}", user, seconds(start), e.getMessage());
            throw e;
        }

        logger.info("[SEARCH] user={} completed in {}s, found {} results", user, seconds(start),
            response.getHits() != null ? response.getHits().size() : 0);

        return response;
    }

    @PostMapping("/analyze")
    public AnalysisResponse analyzeResults(@RequestBody AnalysisRequest request,
                                           Authentication authentication) {
        String user = userName(authentication);
        limit(user, AiRateLimiter.Action.ANALYZE);
        long start = System.currentTimeMillis();
        logger.info("[ANALYSIS] user={} starting analysis for query: {}", user, loggable(request.getQuery()));

        AnalysisResponse response;
        try {
            response = searchService.analyze(request);
        } catch (RuntimeException e) {
            logger.warn("[ANALYSIS] user={} failed after {}s: {}", user, seconds(start), e.getMessage());
            throw e;
        }

        logger.info("[ANALYSIS] user={} completed in {}s", user, seconds(start));

        return response;
    }

    private void limit(String user, AiRateLimiter.Action action) {
        try {
            rateLimiter.acquire(user, action);
        } catch (AiRateLimiter.LimitExceeded e) {
            logger.info("[{}] user={} refused: rate limit, retry after {}s", action, user, e.retryAfterSeconds());
            throw e;
        }
    }

    private static String userName(Authentication authentication) {
        return authentication != null && authentication.getName() != null ? authentication.getName() : "anonymous";
    }

    /**
     * The question as it may go into the log: on one line, with control characters replaced, so
     * that a question cannot add lines that look like another user's request, and cut to a
     * reasonable length.
     */
    static String loggable(String query) {
        if (query == null) {
            return "null";
        }
        String oneLine = query.replaceAll("\\p{Cntrl}", "_");
        return oneLine.length() > LOGGED_QUERY_LENGTH
                ? oneLine.substring(0, LOGGED_QUERY_LENGTH) + "... (" + oneLine.length() + " characters)"
                : oneLine;
    }

    private static double seconds(long start) {
        return (System.currentTimeMillis() - start) / 1000.0;
    }
}
