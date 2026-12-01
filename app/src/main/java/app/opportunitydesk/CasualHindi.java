package app.opportunitydesk;

final class CasualHindi {
    static String command(String prompt) {
        String phrase = AssistantCommand.normalized(prompt).replaceFirst("।$", "").replaceAll("\\s+", " ")
            .replaceFirst("^(?:अच्छा|यार|भाई|acha|achha|yaar|bhai)[, ]+", "")
            .replaceFirst("[, ]+(?:यार|भाई|yaar|bhai|bro)$", "");
        return switch (phrase) {
            case "आज क्या करना है", "आज का प्लान बताओ", "आज का शेड्यूल बताओ", "आज का plan बताओ", "आज का schedule बताओ",
                "aaj kya karna hai", "aaj ka plan batao", "aaj ka schedule batao" -> "plan my day";
            case "इस हफ्ते क्या करना है", "इस हफ़्ते क्या करना है", "हफ्ते का प्लान बताओ", "हफ़्ते का प्लान बताओ",
                "is hafte kya karna hai", "hafte ka plan batao", "week ka plan batao" -> "plan my week";
            case "फोकस शुरू करो", "फोकस चालू करो", "focus शुरू करो", "focus shuru karo", "focus chalu karo", "focus start karo" -> "start focus";
            case "हाँ फोकस शुरू करो", "हां फोकस शुरू करो", "हाँ, फोकस शुरू करो", "हां, फोकस शुरू करो",
                "haan focus shuru karo", "haan, focus shuru karo" -> "confirm focus";
            case "सुनना बंद करो", "sunna band karo" -> "stop listening";
            default -> "";
        };
    }
}
