package com.citypulse.catalog.controller;

import com.citypulse.catalog.service.EventQueryService;
import com.citypulse.catalog.service.FeedbackService;
import org.junit.jupiter.api.Test;
import java.time.Clock;
import org.springframework.beans.factory.annotation.Autowired;
import org.springframework.boot.webmvc.test.autoconfigure.WebMvcTest;
import org.springframework.test.context.bean.override.mockito.MockitoBean;
import org.springframework.test.web.servlet.MockMvc;

import static org.springframework.test.web.servlet.request.MockMvcRequestBuilders.get;
import static org.springframework.test.web.servlet.result.MockMvcResultMatchers.status;

@WebMvcTest
class NoAdminEndpointsTest {

    @Autowired MockMvc mvc;
    @MockitoBean EventQueryService eventQueryService;
    @MockitoBean FeedbackService feedbackService;
    @MockitoBean Clock clock;

    @Test
    void getFeedbackIsMethodNotAllowed() throws Exception {
        mvc.perform(get("/api/v1/feedback").header("X-Admin-Token", "x")).andExpect(status().isMethodNotAllowed());
    }

    // /reports has no POST on that path (POST is /events/{slug}/reports), so it is simply not found
    @Test
    void getReportsIsNotFound() throws Exception {
        mvc.perform(get("/api/v1/reports").header("X-Admin-Token", "x")).andExpect(status().isNotFound());
    }
}
