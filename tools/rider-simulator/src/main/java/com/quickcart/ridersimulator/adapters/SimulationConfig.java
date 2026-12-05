package com.quickcart.ridersimulator.adapters;

import java.util.random.RandomGenerator;

import org.springframework.context.annotation.Bean;
import org.springframework.context.annotation.Configuration;

import com.quickcart.ridersimulator.config.SimProperties;
import com.quickcart.ridersimulator.sim.DispatchApi;
import com.quickcart.ridersimulator.sim.LocationSink;
import com.quickcart.ridersimulator.sim.Simulation;

@Configuration(proxyBeanMethods = false)
class SimulationConfig {

    @Bean
    Simulation simulation(DispatchApi dispatch, LocationSink locations, RandomGenerator random, SimProperties properties) {
        return new Simulation(dispatch, locations, random, properties);
    }
}
