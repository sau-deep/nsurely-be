package com.nsurely.rating;

/**
 * A life's rating details (NS-SH03-001): gender (MALE or FEMALE), whether it uses tobacco or nicotine, and its
 * occupation from the insurer's occupation list. Any of them may be unknown (null); a product whose approved rating
 * basis prices that factor refuses to price the life until it is recorded, instead of assuming a value.
 */
public record RatingProfile(String gender, Boolean tobaccoUser, String occupation) {

    /** Nothing recorded. */
    public static final RatingProfile NONE = new RatingProfile(null, null, null);

    public boolean isEmpty() {
        return gender == null && tobaccoUser == null && (occupation == null || occupation.isBlank());
    }
}
