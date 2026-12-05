package com.quickcart.ridersimulator.api;

import java.util.List;
import java.util.Map;
import java.util.UUID;

import org.springframework.http.HttpStatus;
import org.springframework.http.ProblemDetail;
import org.springframework.web.bind.annotation.ExceptionHandler;
import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RequestParam;
import org.springframework.web.bind.annotation.RestController;

import com.quickcart.ridersimulator.sim.RiderFleet;
import com.quickcart.ridersimulator.sim.SimulatedRider;
import com.quickcart.ridersimulator.sim.Simulation;

/** Demo controls. */
@RestController
@RequestMapping("/admin")
class AdminController {

    private final RiderFleet fleet;
    private final Simulation simulation;

    AdminController(RiderFleet fleet, Simulation simulation) {
        this.fleet = fleet;
        this.simulation = simulation;
    }

    @GetMapping("/riders")
    List<RiderView> riders() {
        return fleet.riders().stream().map(RiderView::of).toList();
    }

    @PostMapping("/riders")
    List<RiderView> resize(@RequestParam int count) {
        return fleet.resize(count).stream().map(RiderView::of).toList();
    }

    @PostMapping("/speed")
    Map<String, Double> speed(@RequestParam double multiplier) {
        simulation.setSpeedMultiplier(multiplier);
        return Map.of("multiplier", simulation.speedMultiplier());
    }

    @ExceptionHandler(IllegalArgumentException.class)
    ProblemDetail invalid(IllegalArgumentException e) {
        ProblemDetail problem = ProblemDetail.forStatusAndDetail(HttpStatus.BAD_REQUEST, e.getMessage());
        problem.setProperty("code", "VALIDATION_FAILED");
        return problem;
    }

    record RiderView(int number, UUID id, String state, double lat, double lng, UUID activeOrderId) {
        static RiderView of(SimulatedRider rider) {
            return new RiderView(rider.number(), rider.id(), rider.state().name(), rider.position().lat(),
                    rider.position().lng(), rider.activeOrderId());
        }
    }
}
