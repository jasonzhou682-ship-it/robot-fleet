package dev.robotfleet.review.web;

import dev.robotfleet.review.application.ReviewService;
import org.springframework.context.annotation.Profile;
import org.springframework.web.bind.annotation.*;

import java.util.UUID;

import static org.springframework.http.HttpStatus.ACCEPTED;

@RestController
@Profile("mysql & mqtt")
@RequestMapping("/api/v1/dispatch/tasks")
public class ReviewApi {
    private final ReviewService service;

    public ReviewApi(ReviewService service) { this.service = service; }

    @PostMapping("/{id}/retry")
    @ResponseStatus(ACCEPTED)
    public void retry(@PathVariable UUID id, @RequestBody ReviewService.Request request) {
        service.retry(id, request);
    }
}
