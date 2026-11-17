package com.peergrab.core.model.review;


public record UserRating(long userId, double ratingAvg, int ratingCount) {}
