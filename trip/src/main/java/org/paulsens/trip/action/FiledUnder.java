package org.paulsens.trip.action;

/**
 * What a budget line or an expense is filed under: a category of its organization's list and, under a Split
 * category, the sub-category chosen for it ({@code part}, null for the category alone). Both are category ids.
 */
record FiledUnder(String category, String part) {
}
