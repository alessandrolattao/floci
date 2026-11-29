package io.floci.aws.services.cloudformation;

import org.junit.jupiter.params.provider.Arguments;

import java.util.stream.Collectors;
import java.util.stream.IntStream;
import java.util.stream.Stream;

/**
 * What an {@code AWS::SES::ConfigurationSet}'s handler answers to several model violations, measured in
 * eu-west-1, 2026-11-29, for the provisioner's test and the stack's: the members besides {@code Name}, and
 * the failure. K129 stands for a 129-character key, V257 for a 257-character value, TAGS50 and TAGS51 for
 * that many tags (see {@link #members}).
 */
public final class SesConfigurationSetViolations {

    private SesConfigurationSetViolations() {
    }

    /**
     * Listed one per line when a value does not convert, the first unknown member alone otherwise, and
     * grouped where their paths meet when every value converts.
     */
    public static Stream<Arguments> severalViolations() {
        return Stream.of(
            Arguments.of("\"DeliveryOptions\": {\"TlsPolicy\": \"BOGUS\", \"MaxDeliverySeconds\": 299}",
                    "Model validation failed (#/DeliveryOptions: 2 schema violations found)\n"
                            + "#/DeliveryOptions/MaxDeliverySeconds: failed validation constraint for keyword [minimum] (#/DeliveryOptions/MaxDeliverySeconds)\n"
                            + "#/DeliveryOptions/TlsPolicy: failed validation constraint for keyword [pattern] (#/DeliveryOptions/TlsPolicy)"),
            Arguments.of("\"Tags\": [{}]",
                    "Model validation failed (#/Tags/0: 2 schema violations found)\n"
                            + "#/Tags/0: required key [Key] not found (#/Tags/0)\n"
                            + "#/Tags/0: required key [Value] not found (#/Tags/0)"),
            Arguments.of("\"Tags\": [{\"Key\": \"K129\", \"Value\": \"V257\"}]",
                    "Model validation failed (#/Tags/0: 2 schema violations found)\n"
                            + "#/Tags/0/Value: expected maxLength: 256, actual: 257 (#/Tags/0/Value)\n"
                            + "#/Tags/0/Key: expected maxLength: 128, actual: 129 (#/Tags/0/Key)"),
            Arguments.of("\"Tags\": [{\"Value\": \"V257\", \"Key\": \"K129\"}]",
                    "Model validation failed (#/Tags/0: 2 schema violations found)\n"
                            + "#/Tags/0/Value: expected maxLength: 256, actual: 257 (#/Tags/0/Value)\n"
                            + "#/Tags/0/Key: expected maxLength: 128, actual: 129 (#/Tags/0/Key)"),
            Arguments.of("\"Tags\": [{\"Key\": \"K129\", \"Value\": \"x\"}], \"DeliveryOptions\": {\"TlsPolicy\": \"BOGUS\"}",
                    "Model validation failed (#: 2 schema violations found)\n"
                            + "#/DeliveryOptions/TlsPolicy: failed validation constraint for keyword [pattern] (#/DeliveryOptions/TlsPolicy)\n"
                            + "#/Tags/0/Key: expected maxLength: 128, actual: 129 (#/Tags/0/Key)"),
            Arguments.of("\"DeliveryOptions\": {\"TlsPolicy\": \"BOGUS\", \"MaxDeliverySeconds\": true}",
                    "Model validation failed (#/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: String\n"
                            + "#/DeliveryOptions/TlsPolicy: failed validation constraint for keyword [pattern])"),
            Arguments.of("\"DeliveryOptions\": {\"TlsPolicy\": \"BOGUS\", \"Bogus\": \"x\"}",
                    "Model validation failed (#: extraneous key [Bogus] is not permitted)"),
            Arguments.of("\"Tags\": [{\"Key\": \"team\", \"Extra\": \"y\"}]",
                    "Model validation failed (#: extraneous key [Extra] is not permitted)"),
            Arguments.of("\"DeliveryOptions\": {\"TlsPolicy\": \"BOGUS\", \"MaxDeliverySeconds\": 299}, \"Tags\": [{\"Key\": \"K129\", \"Value\": \"x\"}]",
                    "Model validation failed (#: 3 schema violations found)\n"
                            + "#/DeliveryOptions: 2 schema violations found (#/DeliveryOptions)\n"
                            + "#/Tags/0/Key: expected maxLength: 128, actual: 129 (#/Tags/0/Key)"),
            Arguments.of("\"Tags\": [{\"Key\": \"K129\", \"Value\": \"x\"}, {\"Value\": \"y\"}]",
                    "Model validation failed (#/Tags: 2 schema violations found)\n"
                            + "#/Tags/0/Key: expected maxLength: 128, actual: 129 (#/Tags/0/Key)\n"
                            + "#/Tags/1: required key [Key] not found (#/Tags/1)"),
            Arguments.of("\"Tags\": [{\"Key\": \"K129\", \"Value\": \"x\"}, TAGS50]",
                    "Model validation failed (#/Tags: 2 schema violations found)\n"
                            + "#/Tags: expected maximum item count: 50, found: 51 (#/Tags)\n"
                            + "#/Tags/0/Key: expected maxLength: 128, actual: 129 (#/Tags/0/Key)"),
            Arguments.of("\"DeliveryOptions\": {\"TlsPolicy\": \"BOGUS\", \"SendingPoolName\": {\"Name\": \"pool\"}, \"MaxDeliverySeconds\": 299}",
                    "Model validation failed (#/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: String\n"
                            + "#/DeliveryOptions/SendingPoolName: expected type: String, found: JSONObject\n"
                            + "#/DeliveryOptions/TlsPolicy: failed validation constraint for keyword [pattern])"),
            Arguments.of("\"DeliveryOptions\": {\"TlsPolicy\": {\"Value\": \"REQUIRE\"}, \"MaxDeliverySeconds\": true}",
                    "Model validation failed (#/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: String\n"
                            + "#/DeliveryOptions/TlsPolicy: expected type: String, found: JSONObject)"),
            Arguments.of("\"DeliveryOptions\": {\"Bogus\": \"x\", \"Other\": \"y\"}",
                    "Model validation failed (#: extraneous key [Bogus] is not permitted)"),
            Arguments.of("\"DeliveryOptions\": {\"Bogus\": \"x\"}, \"Tags\": [{\"Key\": \"team\", \"Value\": \"x\", \"Extra\": \"y\"}]",
                    "Model validation failed (#: extraneous key [Bogus] is not permitted)"),
            Arguments.of("\"DeliveryOptions\": {\"Bogus\": \"x\", \"MaxDeliverySeconds\": true}",
                    "Model validation failed (#/DeliveryOptions: extraneous key [Bogus] is not permitted\n"
                            + "#/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: String)"),
            Arguments.of("\"DeliveryOptions\": {\"TlsPolicy\": {\"Value\": \"REQUIRE\"}, \"MaxDeliverySeconds\": 300}",
                    "Model validation failed (#/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: String\n"
                            + "#/DeliveryOptions/TlsPolicy: expected type: String, found: JSONObject)"),
            Arguments.of("\"Tags\": [{\"Key\": {\"Name\": \"team\"}}]",
                    "Model validation failed (#/Tags/0: required key [Value] not found\n"
                            + "#/Tags/0/Key: expected type: String, found: JSONObject)"),
            Arguments.of("\"DeliveryOptions\": {\"TlsPolicy\": {\"Value\": \"REQUIRE\"}}, \"Tags\": [TAGS51]",
                    "Model validation failed (#/DeliveryOptions/TlsPolicy: expected type: String, found: JSONObject\n"
                            + "#/Tags: expected maximum item count: 50, found: 51)"),
            Arguments.of("\"Tags\": [{\"Value\": \"V257\"}]",
                    "Model validation failed (#/Tags/0: 2 schema violations found)\n"
                            + "#/Tags/0: required key [Key] not found (#/Tags/0)\n"
                            + "#/Tags/0/Value: expected maxLength: 256, actual: 257 (#/Tags/0/Value)"),
            Arguments.of("\"DeliveryOptions\": {\"TlsPolicy\": {\"Value\": \"REQUIRE\"}}, \"Tags\": [{\"Key\": \"K129\", \"Value\": \"x\"}]",
                    "Model validation failed (#/DeliveryOptions/TlsPolicy: expected type: String, found: JSONObject\n"
                            + "#/Tags/0/Key: expected maxLength: 128, actual: 129)"),
            Arguments.of("\"DeliveryOptions\": {\"MaxDeliverySeconds\": true, \"Extra\": \"x\"}",
                    "Model validation failed (#/DeliveryOptions: extraneous key [Extra] is not permitted\n"
                            + "#/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: String)"),
            Arguments.of("\"Tags\": [{\"Key\": {\"Name\": \"team\"}, \"Value\": \"x\"}], \"DeliveryOptions\": {\"Bogus\": \"x\"}",
                    "Model validation failed (#/DeliveryOptions: extraneous key [Bogus] is not permitted\n"
                            + "#/Tags/0/Key: expected type: String, found: JSONObject)"),
            Arguments.of("\"Tags\": [{\"Key\": \"team\", \"Value\": \"x\", \"Extra\": \"y\"}], \"DeliveryOptions\": {\"TlsPolicy\": {\"Value\": \"REQUIRE\"}}",
                    "Model validation failed (#/DeliveryOptions/TlsPolicy: expected type: String, found: JSONObject\n"
                            + "#/Tags/0: extraneous key [Extra] is not permitted)"),
            Arguments.of("\"Tags\": [{\"Bogus\": \"y\", \"Value\": {\"Name\": \"x\"}}]",
                    "Model validation failed (#/Tags/0: required key [Key] not found\n"
                            + "#/Tags/0: extraneous key [Bogus] is not permitted\n"
                            + "#/Tags/0/Value: expected type: String, found: JSONObject)"));
    }

    /** The members {@code measured} with the stand-ins of {@link #severalViolations} written out. */
    public static String members(String measured) {
        return measured.replace("K129", "k".repeat(129)).replace("V257", "v".repeat(257))
                .replace("TAGS50", numberedTags(50)).replace("TAGS51", numberedTags(51));
    }

    /** The tags key1=value1 to key{@code count}=value{@code count}, as list items. */
    public static String numberedTags(int count) {
        return IntStream.rangeClosed(1, count)
                .mapToObj(i -> "{\"Key\": \"key" + i + "\", \"Value\": \"value" + i + "\"}")
                .collect(Collectors.joining(", "));
    }
}
