package com.nsurely.distribution;

import java.util.List;
import java.util.Map;
import java.util.Set;

/**
 * The onboarding documents an agent or broker may file (SCRUM-79), and what each needs entered with it. Which of them
 * an appointment must have is a separate, configurable checklist; this only says what may be uploaded.
 */
final class OnboardingDocumentTypes {

    private static final Set<String> BOTH = Set.of(Intermediary.AGENT, Intermediary.BROKER);
    private static final Set<String> AGENT = Set.of(Intermediary.AGENT);
    private static final Set<String> BROKER = Set.of(Intermediary.BROKER);

    /**
     * One type. {@code multiple}: several separate documents of the type may be on file (one per director, say);
     * otherwise a second copy must be filed as a replacement, so the earlier one is superseded.
     */
    record DocumentType(String type, boolean referenceRequired, boolean expiryRequired, boolean multiple) {
    }

    private record Entry(Set<String> intermediaries, DocumentType type) {
    }

    private static final List<Entry> ALL = List.of(
            entry(BOTH, "Licence", true, true, false),
            entry(AGENT, "Identity document", true, false, false),
            entry(AGENT, "Photograph", false, false, false),
            entry(AGENT, "Qualification certificate", false, false, true),
            entry(BROKER, "Certificate of incorporation", true, false, false),
            entry(BROKER, "Director identity document", true, false, true),
            entry(BROKER, "Beneficial ownership declaration", false, false, false),
            entry(BROKER, "Authorised signatories", false, false, false),
            entry(BROKER, "Staff qualification certificate", false, false, true),
            entry(BOTH, "Proof of address", false, false, false),
            entry(BOTH, "Tax certificate", true, false, false),
            entry(BOTH, "Bank proof", false, false, false),
            entry(BOTH, "Signed agreement", false, false, false),
            entry(BOTH, "AML declaration", false, false, false),
            entry(BOTH, "Specimen signature", false, false, false),
            entry(BOTH, "Indemnity insurance", true, true, false));

    private static final Map<String, List<DocumentType>> BY_INTERMEDIARY = Map.of(
            Intermediary.AGENT, of(Intermediary.AGENT), Intermediary.BROKER, of(Intermediary.BROKER));

    private OnboardingDocumentTypes() {
    }

    static List<DocumentType> forIntermediary(String intermediaryType) {
        return BY_INTERMEDIARY.getOrDefault(intermediaryType, List.of());
    }

    static DocumentType require(String intermediaryType, String documentType) {
        List<DocumentType> allowed = forIntermediary(intermediaryType);
        String wanted = documentType == null ? "" : documentType.trim();
        return allowed.stream().filter(t -> t.type().equals(wanted)).findFirst()
                .orElseThrow(() -> new IllegalArgumentException("Document type must be one of: "
                        + String.join(", ", allowed.stream().map(DocumentType::type).toList()) + "."));
    }

    private static Entry entry(Set<String> intermediaries, String type, boolean reference, boolean expiry,
            boolean multiple) {
        return new Entry(intermediaries, new DocumentType(type, reference, expiry, multiple));
    }

    private static List<DocumentType> of(String intermediaryType) {
        return ALL.stream().filter(e -> e.intermediaries().contains(intermediaryType)).map(Entry::type).toList();
    }
}
