package com.floci.test;

import org.junit.jupiter.api.AfterAll;
import org.junit.jupiter.api.BeforeAll;
import org.junit.jupiter.api.DisplayName;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.GetConfigurationSetResponse;

import java.time.Duration;
import java.util.ArrayList;
import java.util.List;

import static org.assertj.core.api.Assertions.assertThat;

/**
 * An AWS::SES::ConfigurationSet read as its resource handler reads it, through the CloudFormation SDK client.
 * Measured on AWS (eu-west-1, 2026-11-29 and 2026-12-20): what the schema does not allow fails the resource with
 * every violation of the model, and an option declared empty is an option switched off.
 */
@DisplayName("CloudFormation SES configuration set model")
class CloudFormationSesConfigurationSetModelTest {

    private static final Duration DEPLOY_TIMEOUT =
            TestFixtures.isRealAws() ? Duration.ofMinutes(10) : Duration.ofSeconds(10);
    private static final List<String> STACKS = new ArrayList<>();

    private static CloudFormationClient cfn;

    @BeforeAll
    static void setup() {
        cfn = TestFixtures.cloudFormationClient();
    }

    @AfterAll
    static void cleanup() {
        if (cfn != null) {
            // DeleteStack answers for a stack that is gone too, so a failure here is a real one.
            STACKS.forEach(stack -> cfn.deleteStack(request -> request.stackName(stack)));
            cfn.close();
        }
    }

    @ParameterizedTest(name = "{0}")
    @DisplayName("what the schema does not allow fails the stack in the handler's words")
    @CsvSource(delimiter = '|', quoteCharacter = '`', value = {
            "\"DeliveryOptions\": {\"Bogus\": \"x\"} | (#: extraneous key [Bogus] is not permitted)",
            "\"DeliveryOptions\": {\"Bogus\": \"x\", \"MaxDeliverySeconds\": true}"
                    + " | (#/DeliveryOptions: extraneous key [Bogus] is not permitted\\n"
                    + "#/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: String)",
            "\"DeliveryOptions\": {\"MaxDeliverySeconds\": 50401}"
                    + " | (#/DeliveryOptions/MaxDeliverySeconds: failed validation constraint for keyword [maximum])",
            "\"Tags\": [{}] | (#/Tags/0: 2 schema violations found)\\n"
                    + "#/Tags/0: required key [Key] not found (#/Tags/0)\\n"
                    + "#/Tags/0: required key [Value] not found (#/Tags/0)"})
    void whatTheSchemaDoesNotAllowFailsTheStack(String properties, String violations) throws InterruptedException {
        String stack = deploy(properties);

        assertThat(TestFixtures.awaitStackTerminal(cfn, stack, DEPLOY_TIMEOUT)).isEqualTo("ROLLBACK_COMPLETE");
        assertThat(reasons(stack)).anyMatch(
                reason -> reason.contains("Model validation failed " + violations.replace("\\n", "\n")));
    }

    @Test
    @DisplayName("empty options and a fraction are read as the handler reads them")
    void emptyOptionsAndAFractionAreReadAsTheHandlerReadsThem() throws InterruptedException {
        String stack = deploy("\"SendingOptions\": {}, \"ReputationOptions\": {},"
                + " \"DeliveryOptions\": {\"MaxDeliverySeconds\": 450.5}");
        assertThat(TestFixtures.awaitStackTerminal(cfn, stack, DEPLOY_TIMEOUT)).isEqualTo("CREATE_COMPLETE");

        try (SesV2Client ses = TestFixtures.sesV2Client()) {
            GetConfigurationSetResponse set = ses.getConfigurationSet(request -> request.configurationSetName(stack));
            assertThat(set.sendingOptions().sendingEnabled()).isFalse();
            assertThat(set.reputationOptions().reputationMetricsEnabled()).isFalse();
            assertThat(set.deliveryOptions().maxDeliverySeconds()).isEqualTo(450L);
        }
    }

    /** Creates a stack whose one configuration set is named after it and has {@code properties}. */
    private static String deploy(String properties) {
        String stack = TestFixtures.uniqueName("compat-cfn-ses-set");
        STACKS.add(stack);
        cfn.createStack(request -> request.stackName(stack).templateBody("""
                {
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": {"Name": "%s", %s}
                    }
                  }
                }
                """.formatted(stack, properties)));
        return stack;
    }

    private static List<String> reasons(String stackName) {
        return cfn.describeStackEvents(request -> request.stackName(stackName)).stackEvents().stream()
                .map(StackEvent::resourceStatusReason)
                .filter(reason -> reason != null)
                .toList();
    }
}
