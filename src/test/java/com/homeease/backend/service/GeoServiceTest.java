package com.homeease.backend.service;

import com.fasterxml.jackson.databind.ObjectMapper;
import org.junit.jupiter.api.Test;
import org.springframework.http.HttpMethod;
import org.springframework.http.HttpStatus;
import org.springframework.http.MediaType;
import org.springframework.http.client.SimpleClientHttpRequestFactory;
import org.springframework.test.util.ReflectionTestUtils;
import org.springframework.test.web.client.MockRestServiceServer;
import org.springframework.web.client.RestTemplate;

import java.util.Map;

import static org.assertj.core.api.Assertions.assertThat;
import static org.hamcrest.Matchers.containsString;
import static org.springframework.test.web.client.ExpectedCount.once;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.header;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.method;
import static org.springframework.test.web.client.match.MockRestRequestMatchers.requestTo;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withStatus;
import static org.springframework.test.web.client.response.MockRestResponseCreators.withSuccess;

class GeoServiceTest {

    private static final ObjectMapper MAPPER = new ObjectMapper();
    private static final String DUMMY_KEY = "AIzaSyUnitTestDummyKeyNotReal00000000000";

    @Test
    void default_constructor_configures_bounded_http_timeouts() {
        GeoService service = new GeoService(MAPPER);
        RestTemplate rt = (RestTemplate) ReflectionTestUtils.getField(service, "restTemplate");
        assertThat(rt).isNotNull();
        assertThat(rt.getRequestFactory()).isInstanceOf(SimpleClientHttpRequestFactory.class);
        SimpleClientHttpRequestFactory factory = (SimpleClientHttpRequestFactory) rt.getRequestFactory();
        Integer connectTimeout = (Integer) ReflectionTestUtils.getField(factory, "connectTimeout");
        Integer readTimeout = (Integer) ReflectionTestUtils.getField(factory, "readTimeout");
        assertThat(connectTimeout).isPositive().isLessThanOrEqualTo(5000);
        assertThat(readTimeout).isPositive().isLessThanOrEqualTo(10000);
    }

    @Test
    void reverse_geocode_parses_address_and_caches_result() {
        RestTemplate rt = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(rt);
        GeoService service = new GeoService(MAPPER, rt);
        ReflectionTestUtils.setField(service, "googleMapsApiKey", DUMMY_KEY);

        String geocodeJson = """
                {
                  "status": "OK",
                  "results": [{
                    "place_id": "ChIJtest123",
                    "formatted_address": "Hitech City, Hyderabad, Telangana 500081, India",
                    "geometry": {"location": {"lat": 17.4485, "lng": 78.3748}},
                    "address_components": [
                      {"long_name": "Hyderabad", "types": ["locality"]},
                      {"long_name": "Telangana", "types": ["administrative_area_level_1"]},
                      {"long_name": "500081", "types": ["postal_code"]}
                    ]
                  }]
                }
                """;

        server.expect(once(), requestTo(containsString("https://maps.googleapis.com/maps/api/geocode/json?latlng=17.4485,78.3748")))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(geocodeJson, MediaType.APPLICATION_JSON));

        Map<String, Object> first = service.reverseGeocode(17.4485, 78.3748);
        Map<String, Object> second = service.reverseGeocode(17.4485, 78.3748);

        assertThat(first.get("displayName")).isEqualTo("Hitech City, Hyderabad, Telangana 500081, India");
        assertThat(first.get("pincode")).isEqualTo("500081");
        assertThat(first.get("city")).isEqualTo("Hyderabad");
        assertThat(second).isEqualTo(first);
        server.verify();
    }

    @Test
    void geocode_pincode_returns_coordinates_and_caches() {
        RestTemplate rt = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(rt);
        GeoService service = new GeoService(MAPPER, rt);
        ReflectionTestUtils.setField(service, "googleMapsApiKey", DUMMY_KEY);

        String geocodeJson = """
                {
                  "status": "OK",
                  "results": [{
                    "geometry": {"location": {"lat": 17.4485, "lng": 78.3748}}
                  }]
                }
                """;

        server.expect(once(), requestTo(containsString("components=country:in%7Cpostal_code:500081")))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(geocodeJson, MediaType.APPLICATION_JSON));

        double[] first = service.geocodePincode("500081");
        double[] second = service.geocodePincode("500081");

        assertThat(first).containsExactly(17.4485, 78.3748);
        assertThat(second).containsExactly(17.4485, 78.3748);
        server.verify();
    }

    @Test
    void directions_supports_routes_api_key_fallback_and_header_auth() {
        RestTemplate rt = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(rt);
        GeoService service = new GeoService(MAPPER, rt);
        ReflectionTestUtils.setField(service, "googleRoutesApiKey", DUMMY_KEY);

        String routesJson = """
                {
                  "routes": [{
                    "distanceMeters": 1850,
                    "duration": "320s",
                    "polyline": {"encodedPolyline": "_p~iF~ps|U_ulLnnqC_mqNvxq`@"}
                  }]
                }
                """;

        server.expect(once(), requestTo("https://routes.googleapis.com/directions/v2:computeRoutes"))
                .andExpect(method(HttpMethod.POST))
                .andExpect(header("X-Goog-Api-Key", DUMMY_KEY))
                .andRespond(withSuccess(routesJson, MediaType.APPLICATION_JSON));

        Map<String, Object> result = service.getDirections(17.4485, 78.3748, 17.4585, 78.3848);

        assertThat(result.get("found")).isEqualTo(true);
        assertThat(result.get("provider")).isEqualTo("google");
        assertThat(result.get("distanceMeters")).isEqualTo(1850L);
        assertThat(result.get("durationSeconds")).isEqualTo(320L);
        server.verify();
    }

    @Test
    void place_detail_falls_back_to_geocoding_api_when_places_api_is_restricted() {
        RestTemplate rt = new RestTemplate();
        MockRestServiceServer server = MockRestServiceServer.createServer(rt);
        GeoService service = new GeoService(MAPPER, rt);
        ReflectionTestUtils.setField(service, "googleMapsApiKey", DUMMY_KEY);

        String geocodeJson = """
                {
                  "status": "OK",
                  "results": [{
                    "formatted_address": "Madhapur, Hyderabad 500081",
                    "geometry": {"location": {"lat": 17.4486, "lng": 78.3908}},
                    "address_components": [
                      {"long_name": "Hyderabad", "types": ["locality"]},
                      {"long_name": "Telangana", "types": ["administrative_area_level_1"]},
                      {"long_name": "500081", "types": ["postal_code"]}
                    ]
                  }]
                }
                """;

        server.expect(once(), requestTo("https://places.googleapis.com/v1/places/ChIJabc"))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withStatus(HttpStatus.FORBIDDEN).body("{\"error\":{\"status\":\"PERMISSION_DENIED\"}}"));

        server.expect(once(), requestTo(containsString("https://maps.googleapis.com/maps/api/geocode/json?place_id=ChIJabc")))
                .andExpect(method(HttpMethod.GET))
                .andRespond(withSuccess(geocodeJson, MediaType.APPLICATION_JSON));

        Map<String, Object> detail = service.getPlaceDetail("ChIJabc");

        assertThat(detail.get("lat")).isEqualTo(17.4486);
        assertThat(detail.get("lon")).isEqualTo(78.3908);
        assertThat(detail.get("displayName")).isEqualTo("Madhapur, Hyderabad 500081");
        assertThat(detail.get("pincode")).isEqualTo("500081");
        server.verify();
    }

    @Test
    void sanitize_error_redacts_api_keys_from_exception_messages() {
        RuntimeException ex = new RuntimeException(
                "I/O error on GET request for \"https://maps.googleapis.com/maps/api/geocode/json?latlng=17.4,78.3&key="
                        + DUMMY_KEY + "&language=en\": Connection timed out");
        String sanitized = GeoService.sanitizeError(ex);
        assertThat(sanitized).doesNotContain(DUMMY_KEY);
        assertThat(sanitized).contains("key=<redacted>");
    }
}
