package ro.alacrity.kina.domain;

import com.fasterxml.jackson.annotation.JsonInclude;
import com.fasterxml.jackson.annotation.JsonProperty;
import com.fasterxml.jackson.annotation.JsonPropertyOrder;

import java.util.List;

/**
 * {@code {"project": "...", "results": [SearchResponse...]}}, in request order. {@code project} is the request's
 * project as recorded in the audit log (DESIGN.md 3.9), omitted when none was given; each result carries it too.
 */
@JsonPropertyOrder({"project", "results"})
public record BatchSearchResponse(
        @JsonProperty("results") List<SearchResponse> results,
        @JsonProperty("project") @JsonInclude(JsonInclude.Include.NON_NULL) String project) {

    public BatchSearchResponse {
        results = results == null ? List.of() : List.copyOf(results);
    }

    /** Without a project. */
    public BatchSearchResponse(List<SearchResponse> results) {
        this(results, null);
    }

    /** This response and every result with {@code project} set (null leaves it out). */
    public BatchSearchResponse withProject(String project) {
        return new BatchSearchResponse(results.stream().map(r -> r.withProject(project)).toList(), project);
    }
}
