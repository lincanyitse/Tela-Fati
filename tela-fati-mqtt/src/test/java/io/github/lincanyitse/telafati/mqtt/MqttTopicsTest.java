package io.github.lincanyitse.telafati.mqtt;

import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

import org.junit.jupiter.api.Test;

class MqttTopicsTest {

    @Test
    void singleAndMultiLevelWildcardsFollowSpec() {
        assertTrue(MqttTopics.matches("sport/tennis/player1", "sport/tennis/player1"));
        assertFalse(MqttTopics.matches("sport/tennis/player1", "sport/tennis/player2"));
        assertTrue(MqttTopics.matches("sport/+", "sport/"));
        assertTrue(MqttTopics.matches("sport/+", "sport/tennis"));
        assertFalse(MqttTopics.matches("sport/+", "sport/tennis/player1"));
        assertTrue(MqttTopics.matches("+/+", "/finance"));
        assertTrue(MqttTopics.matches("/+", "/finance"));
        assertFalse(MqttTopics.matches("+", "/finance"));
        assertTrue(MqttTopics.matches("sport//temp", "sport//temp"));
        assertTrue(MqttTopics.matches("sport/+/temp", "sport//temp"));
    }

    @Test
    void hashMatchesParentAndChildrenOnlyAtTail() {
        assertTrue(MqttTopics.matches("sport/#", "sport"));
        assertTrue(MqttTopics.matches("sport/#", "sport/"));
        assertTrue(MqttTopics.matches("sport/#", "sport/tennis/player1"));
        assertTrue(MqttTopics.matches("#", "a/b/c"));
        assertFalse(MqttTopics.matches("sport/#", "sporty"));
        assertFalse(MqttTopics.matches("sport/#", "sport2/x"));
        assertFalse(MqttTopics.matches("a/#/b", "a/x/b"));
        assertFalse(MqttTopics.matches("a/b#", "a/bcd"));
    }

    @Test
    void systemTopicsAreIsolatedFromRootWildcards() {
        assertFalse(MqttTopics.matches("#", "$SYS/broker/clients"));
        assertFalse(MqttTopics.matches("+/broker/clients", "$SYS/broker/clients"));
        assertTrue(MqttTopics.matches("$SYS/#", "$SYS/broker/clients"));
        assertTrue(MqttTopics.matches("$SYS/+/clients", "$SYS/broker/clients"));
    }

    @Test
    void filterAndPublishValidation() {
        assertTrue(MqttTopics.isValidFilter("a/+/c/#"));
        assertFalse(MqttTopics.isValidFilter("a/#/b"));
        assertFalse(MqttTopics.isValidFilter("a/b+c"));
        assertFalse(MqttTopics.isValidFilter(""));
        assertTrue(MqttTopics.isValidPublishTopic("a/b"));
        assertFalse(MqttTopics.isValidPublishTopic("a/+"));
        assertFalse(MqttTopics.isValidPublishTopic(""));
        assertFalse(MqttTopics.isValidPublishTopic(null));
    }
}
