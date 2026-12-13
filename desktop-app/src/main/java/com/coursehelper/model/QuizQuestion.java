package com.coursehelper.model;

import com.fasterxml.jackson.annotation.JsonIgnore;

import java.util.HashSet;
import java.util.List;

public record QuizQuestion(String id, String question, boolean multiple, List<String> options) {
    @JsonIgnore
    public boolean isUsable() {
        return id != null && !id.isBlank() && id.length() <= 64
                && question != null && !question.isBlank() && question.length() <= 1000
                && options != null && options.size() >= 2 && options.size() <= 12
                && options.stream().allMatch(option -> option != null && !option.isBlank() && option.length() <= 300)
                && new HashSet<>(options).size() == options.size();
    }
}
