package com.quickcart.mockpsp.api;

import org.springframework.web.bind.annotation.GetMapping;
import org.springframework.web.bind.annotation.PostMapping;
import org.springframework.web.bind.annotation.RequestBody;
import org.springframework.web.bind.annotation.RequestMapping;
import org.springframework.web.bind.annotation.RestController;

import com.quickcart.mockpsp.chaos.Chaos;
import com.quickcart.mockpsp.config.PspProperties;

/** Replaces all chaos settings at once; GET first to edit the current ones. */
@RestController
@RequestMapping("/admin/chaos")
class AdminChaosController {

    private final Chaos chaos;

    AdminChaosController(Chaos chaos) {
        this.chaos = chaos;
    }

    @GetMapping
    PspProperties.Chaos get() {
        return chaos.settings();
    }

    @PostMapping
    PspProperties.Chaos set(@RequestBody PspProperties.Chaos settings) {
        chaos.update(settings);
        return chaos.settings();
    }
}
