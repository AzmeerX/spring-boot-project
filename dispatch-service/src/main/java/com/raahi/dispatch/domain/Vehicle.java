package com.raahi.dispatch.domain;

import java.util.Objects;

/**
 * The vehicle a driver operates. Immutable value object: it is captured at
 * registration and currently not editable, so a mismatch between the car a
 * rider was promised and the car that arrives cannot happen silently.
 */
public final class Vehicle {

    public enum Type {
        SEDAN,
        SUV,
        VAN,
        BIKE
    }

    private final Type type;
    private final String model;
    private final String plateNumber;
    private final String color;

    public Vehicle(Type type, String model, String plateNumber, String color) {
        this.type = Objects.requireNonNull(type, "type");
        this.model = requireText(model, "model");
        this.plateNumber = requireText(plateNumber, "plateNumber");
        this.color = requireText(color, "color");
    }

    private static String requireText(String value, String field) {
        if (value == null || value.trim().isEmpty()) {
            throw new IllegalArgumentException(field + " is required");
        }
        return value.trim();
    }

    public Type getType() {
        return type;
    }

    public String getModel() {
        return model;
    }

    public String getPlateNumber() {
        return plateNumber;
    }

    public String getColor() {
        return color;
    }

    @Override
    public boolean equals(Object o) {
        if (this == o) {
            return true;
        }
        if (!(o instanceof Vehicle)) {
            return false;
        }
        Vehicle vehicle = (Vehicle) o;
        return type == vehicle.type
                && model.equals(vehicle.model)
                && plateNumber.equals(vehicle.plateNumber)
                && color.equals(vehicle.color);
    }

    @Override
    public int hashCode() {
        return Objects.hash(type, model, plateNumber, color);
    }

    @Override
    public String toString() {
        return type + " " + model + " (" + plateNumber + ")";
    }
}
