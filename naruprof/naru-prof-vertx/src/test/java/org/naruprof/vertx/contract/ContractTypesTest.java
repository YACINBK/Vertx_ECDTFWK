package org.naruprof.vertx.contract;

import static org.assertj.core.api.Assertions.assertThat;
import static org.assertj.core.api.Assertions.assertThatThrownBy;

import java.util.ArrayList;
import java.util.List;
import org.junit.jupiter.api.Test;
import org.naruprof.vertx.contract.facade.ProfileSummary;
import org.naruprof.vertx.contract.transport.FacadeRequest;
import org.naruprof.vertx.contract.transport.FacadeResponse;
import org.naruprof.vertx.contract.transport.Header;
import org.naruprof.vertx.contract.transport.HttpMethod;
import org.naruprof.vertx.contract.transport.QueryParameter;
import org.naruprof.vertx.contract.transport.RequestBody;
import org.naruprof.vertx.contract.transport.ResponseBody;

class ContractTypesTest {

    private static final RequestBody EMPTY_REQUEST = subscriber -> subscriber.onComplete();
    private static final ResponseBody EMPTY_RESPONSE = subscriber -> subscriber.onComplete();

    @Test
    void requestCopiesOrderedValuesWithoutExposingMutableLists() {
        List<QueryParameter> query = new ArrayList<>(List.of(
                new QueryParameter("tag", "first"),
                new QueryParameter("tag", "second")));
        List<Header> headers = new ArrayList<>(List.of(new Header("X-Test", "one")));

        FacadeRequest request = new FacadeRequest(
                HttpMethod.GET,
                "/api/example",
                query,
                headers,
                EMPTY_REQUEST);

        query.add(new QueryParameter("tag", "third"));
        headers.clear();

        assertThat(request.query()).extracting(QueryParameter::value)
                .containsExactly("first", "second");
        assertThat(request.headers()).extracting(Header::value)
                .containsExactly("one");
    }

    @Test
    void summaryUsesOpaqueProfileIdAndUnsignedDecimalCounters() {
        ProfileSummary summary = new ProfileSummary(
                "f7933216-20db-49cb-90e0-3a9d5396966d",
                "3",
                "1",
                "1",
                "2",
                "1");

        assertThat(summary.profileId()).startsWith("f793");
        assertThat(summary.sequence()).isEqualTo("3");
    }

    @Test
    void invalidSummaryCounterIsRejected() {
        assertThatThrownBy(() -> new ProfileSummary("profile", "3.5", "1", "1", "2", "1"))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("sequence");
    }

    @Test
    void responseRejectsNonHttpStatus() {
        assertThatThrownBy(() -> new FacadeResponse(99, List.of(), EMPTY_RESPONSE))
                .isInstanceOf(IllegalArgumentException.class)
                .hasMessageContaining("status");
    }

    @Test
    void profileSummaryAcceptsUint64DecimalsOnly() {
        new ProfileSummary("p", "18446744073709551615", "0", "0", "0", "0");
        assertThatThrownBy(() -> new ProfileSummary("p", "18446744073709551616", "0", "0", "0", "0"))
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProfileSummary("p", "\u0663", "0", "0", "0", "0"))
                .as("non-ASCII digits")
                .isInstanceOf(IllegalArgumentException.class);
        assertThatThrownBy(() -> new ProfileSummary("p", "-1", "0", "0", "0", "0"))
                .isInstanceOf(IllegalArgumentException.class);
    }
}
