package org.paulsens.trip.api.dto;

/**
 * Where an order is handed over, as a buyer reads it: a pickup location the store has open, or the snapshot an
 * order kept of one. {@code taxLabel} and {@code ratePpm} are the sales tax collected there (blank and 0 for a
 * store that collects none); the per-level breakdown and the per-category overrides are the store's own.
 *
 * @param ratePpm the combined rate in parts per million of the taxable amount: {@code 82500} is 8.25%,
 *                {@code 83750} is 8.375%. Divide by 10,000 for the percent; up to four decimals are significant.
 */
public record StorePickupDto(String id, String name, String address, String instructions, String taxLabel,
        int ratePpm) {
}
