package com.careclaim.assistant;

import com.fasterxml.jackson.databind.JsonNode;

interface AssistantProvider {
    default boolean available() { return true; }

    JsonNode analyze(String instructions, String source);
}
