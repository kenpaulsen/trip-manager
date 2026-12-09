package org.paulsens.trip.api.dto;

import java.util.List;
import java.util.Map;

/**
 * One option of a store product ("Size") with its values in order, and the swatch color of the values that have
 * one ({@code #rrggbb} by value).
 */
public record StoreOptionDto(String name, List<String> values, Map<String, String> swatches) {
}
