package io.floci.aws.services.cloudformation;

import io.floci.aws.services.ses.SesConfigurationSetService;
import io.floci.aws.services.ses.SesIdentityService;
import io.floci.aws.testing.AwsTestClients;
import io.floci.aws.testing.CfnStackWaits;
import io.quarkus.test.junit.QuarkusTest;
import jakarta.inject.Inject;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.BeforeEach;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.Arguments;
import org.junit.jupiter.params.provider.MethodSource;
import software.amazon.awssdk.regions.Region;
import software.amazon.awssdk.services.cloudformation.CloudFormationClient;
import software.amazon.awssdk.services.cloudformation.model.CloudFormationException;
import software.amazon.awssdk.services.cloudformation.model.Parameter;
import software.amazon.awssdk.services.cloudformation.model.Stack;
import software.amazon.awssdk.services.cloudformation.model.StackEvent;
import software.amazon.awssdk.services.sesv2.SesV2Client;
import software.amazon.awssdk.services.sesv2.model.DeliveryOptions;
import software.amazon.awssdk.services.sesv2.model.NotFoundException;
import software.amazon.awssdk.services.sesv2.model.Tag;
import software.amazon.awssdk.services.sesv2.model.TlsPolicy;

import java.time.Duration;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.regex.Pattern;
import java.util.stream.Collectors;
import java.util.stream.Stream;

import static org.awaitility.Awaitility.await;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;

@QuarkusTest
class CloudFormationSesConfigurationSetIntegrationTest {
    private CloudFormationClient cfn;
    private SesV2Client ses;
    private String stackName;
    private String dedicatedIpPool;
    private boolean deleted;

    @Inject
    SesConfigurationSetService configurationSets;

    @Inject
    SesIdentityService identities;

    @BeforeEach
    void setUp() {
        cfn = AwsTestClients.create(CloudFormationClient.builder(), "test", Region.US_EAST_1);
        ses = AwsTestClients.create(SesV2Client.builder(), "test", Region.US_EAST_1);
        stackName = "cfn-ses-set-" + Long.toString(System.nanoTime(), 36);
        dedicatedIpPool = null;
        deleted = false;
    }

    @AfterEach
    void cleanUp() {
        try {
            if (!deleted) {
                cfn.deleteStack(request -> request.stackName(stackName));
                await().atMost(Duration.ofSeconds(15)).until(this::stackIsGone);
            }
            if (dedicatedIpPool != null) {
                ses.deleteDedicatedIpPool(request -> request.poolName(dedicatedIpPool));
            }
        } finally {
            cfn.close();
            ses.close();
        }
    }

    @Test
    void configurationSetRefCreatesTheSetBeforeItsEmailIdentityAndDeletesBoth() {
        String setName = stackName + "-delivery";
        String email = stackName + "@example.com";
        String template = """
                {
                  "AWSTemplateFormatVersion": "2010-09-09",
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": {"Name": "%s"}
                    },
                    "Identity": {
                      "Type": "AWS::SES::EmailIdentity",
                      "Properties": {
                        "EmailIdentity": "%s",
                        "ConfigurationSetAttributes": {
                          "ConfigurationSetName": {"Ref": "ConfigurationSet"}
                        }
                      }
                    }
                  },
                  "Outputs": {
                    "ConfigurationSetRef": {"Value": {"Ref": "ConfigurationSet"}}
                  }
                }
                """.formatted(setName, email);

        cfn.createStack(request -> request.stackName(stackName).templateBody(template));
        Stack stack = CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");

        assertEquals(setName, stack.outputs().getFirst().outputValue());
        assertEquals(setName, configurationSets.get(setName, "us-east-1").getName());
        assertEquals(setName, identities.getIdentityVerificationAttributes(email, "us-east-1")
                .getConfigurationSetName());

        cfn.deleteStack(request -> request.stackName(stackName));
        await().atMost(Duration.ofSeconds(15)).untilAsserted(() -> {
            assertNull(configurationSets.find(setName, "us-east-1").orElse(null));
            assertNull(identities.getIdentityVerificationAttributes(email, "us-east-1"));
        });
        await().atMost(Duration.ofSeconds(15)).until(this::stackIsGone);
        deleted = true;
    }

    @Test
    void addingTheExistingGeneratedNameIsRefusedAndRollsBack() {
        String generated = createUnnamedConfigurationSet();
        String updatedTemplate = configurationSetTemplate("{\"Name\": \"" + generated + "\"}");
        cfn.updateStack(request -> request.stackName(stackName).templateBody(updatedTemplate));

        Stack rolledBack = CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertTrue(CfnStackWaits.failedResourceReason(stackName).contains("custom-named resource requires"));
        assertEquals(generated, rolledBack.outputs().getFirst().outputValue());
        assertEquals(generated, configurationSets.get(generated, "us-east-1").getName());
    }

    @Test
    void replacingTheGeneratedNameRollsBackAfterADependentResourceFails() {
        String generated = createUnnamedConfigurationSet();
        String replacement = stackName + "-named";
        updateWithDependentFailure("{\"Name\": \"" + replacement + "\"}");

        Stack rolledBack = CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(generated, rolledBack.outputs().getFirst().outputValue());
        assertEquals(generated, configurationSets.get(generated, "us-east-1").getName());
        assertNull(configurationSets.find(replacement, "us-east-1").orElse(null));
    }

    @Test
    void deliveryOptionsAreSetOnCreateAndUpdatedInPlaceUntilAnUpdateRemovesThem() {
        String setName = stackName + "-tls";

        Stack created = CfnStackWaits.createStack(cfn, stackName, configurationSetTemplate("""
                {"Name": "%s", "DeliveryOptions": {"TlsPolicy": "REQUIRE", "MaxDeliverySeconds": 300}}
                """.formatted(setName)), "CREATE_COMPLETE");

        assertEquals(setName, created.outputs().getFirst().outputValue());
        DeliveryOptions options = deliveryOptions(setName);
        assertEquals(TlsPolicy.REQUIRE, options.tlsPolicy());
        assertEquals(300L, options.maxDeliverySeconds());
        assertNull(options.sendingPoolName());

        Stack updated = CfnStackWaits.updateStack(cfn, stackName, configurationSetTemplate("""
                {"Name": "%s", "DeliveryOptions": {"TlsPolicy": "OPTIONAL"}}
                """.formatted(setName)), "UPDATE_COMPLETE");

        assertEquals(setName, updated.outputs().getFirst().outputValue());
        options = deliveryOptions(setName);
        assertEquals(TlsPolicy.OPTIONAL, options.tlsPolicy());
        assertNull(options.maxDeliverySeconds());
        assertNull(options.sendingPoolName());

        CfnStackWaits.updateStack(cfn, stackName,
                configurationSetTemplate("{\"Name\": \"" + setName + "\"}"), "UPDATE_COMPLETE");

        assertNoDeliveryOption(setName);
    }

    @Test
    void deliveryOptionsNameAnExistingDedicatedIpPool() {
        String setName = stackName + "-pool";
        String pool = stackName + "-pool";
        ses.createDedicatedIpPool(request -> request.poolName(pool));
        dedicatedIpPool = pool;

        CfnStackWaits.createStack(cfn, stackName, configurationSetTemplate("""
                {"Name": "%s", "DeliveryOptions": {"TlsPolicy": "REQUIRE", "SendingPoolName": "%s"}}
                """.formatted(setName, pool)), "CREATE_COMPLETE");

        DeliveryOptions options = deliveryOptions(setName);
        assertEquals(TlsPolicy.REQUIRE, options.tlsPolicy());
        assertEquals(pool, options.sendingPoolName());
    }

    @Test
    void maxDeliverySecondsCloudFormationReadsAsANumberIsSetAsItsWholeSeconds() {
        Map<String, String> written = new LinkedHashMap<>();
        written.put("text", "\"300\"");
        written.put("spaced", "\" 300\"");
        written.put("signed", "\"+300\"");
        written.put("fraction-text", "\"450.5\"");
        written.put("fraction", "450.5");
        written.put("parameter", "{\"Ref\": \"Seconds\"}");
        StringBuilder resources = new StringBuilder();
        for (Map.Entry<String, String> set : written.entrySet()) {
            resources.append(resources.isEmpty() ? "" : ",").append("""
                    "%s": {"Type": "AWS::SES::ConfigurationSet",
                      "Properties": {"Name": "%s", "DeliveryOptions": {"MaxDeliverySeconds": %s}}}
                    """.formatted(set.getKey().replace("-", ""), stackName + "-" + set.getKey(), set.getValue()));
        }
        String template = """
                {"Parameters": {"Seconds": {"Type": "Number"}}, "Resources": {%s}}
                """.formatted(resources);

        cfn.createStack(request -> request.stackName(stackName).templateBody(template)
                .parameters(Parameter.builder().parameterKey("Seconds").parameterValue("600").build()));
        CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");

        Map<String, Long> set = new LinkedHashMap<>();
        for (String key : written.keySet()) {
            set.put(key, deliveryOptions(stackName + "-" + key).maxDeliverySeconds());
        }
        assertEquals(Map.of("text", 300L, "spaced", 300L, "signed", 300L, "fraction-text", 450L, "fraction", 450L,
                "parameter", 600L), set);
    }

    @ParameterizedTest
    @MethodSource("refusedDeliveryOptions")
    void deliveryOptionsAwsRefusesFailTheCreateWithItsMessage(String options, String reason) {
        String setName = stackName + "-tls";
        cfn.createStack(request -> request.stackName(stackName).templateBody(configurationSetTemplate(
                "{\"Name\": \"" + setName + "\", \"DeliveryOptions\": "
                        + options.replace("<pool>", stackName + "-no-such-pool") + "}")));

        String failure = refusedCreateReason(setName);
        assertTrue(failure.matches(reason.replace("<pool>", stackName + "-no-such-pool")), failure);
    }

    static Stream<Arguments> refusedDeliveryOptions() {
        String sdkCall = " \\(Service: SesV2, Status Code: 400, Request ID: [0-9a-f-]{36}\\) \\(SDK Attempt Count: 1\\)";
        return Stream.of(
                Arguments.of("{\"TlsPolicy\": \"BOGUS\"}", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions/TlsPolicy: failed validation constraint for keyword [pattern])")),
                Arguments.of("{\"MaxDeliverySeconds\": 299}", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions/MaxDeliverySeconds: failed validation constraint for keyword [minimum])")),
                Arguments.of("{\"MaxDeliverySeconds\": 299.5}", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions/MaxDeliverySeconds: failed validation constraint for keyword [minimum])")),
                Arguments.of("{\"MaxDeliverySeconds\": 50401}", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions/MaxDeliverySeconds: failed validation constraint for keyword [maximum])")),
                Arguments.of("{\"MaxDeliverySeconds\": \"abc\"}", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: String)")),
                Arguments.of("\"REQUIRE\"", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions: expected type: JSONObject, found: String)")),
                Arguments.of("[\"REQUIRE\"]", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions: expected type: JSONObject, found: JSONArray)")),
                Arguments.of("5", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions: expected type: JSONObject, found: String)")),
                Arguments.of("true", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions: expected type: JSONObject, found: String)")),
                Arguments.of("{\"MaxDeliverySeconds\": true}", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: String)")),
                Arguments.of("{\"MaxDeliverySeconds\": {\"Seconds\": 300}}", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: JSONObject)")),
                Arguments.of("{\"MaxDeliverySeconds\": [300]}", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: JSONArray)")),
                Arguments.of("{\"TlsPolicy\": {\"Value\": \"REQUIRE\"}}", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions/TlsPolicy: expected type: String, found: JSONObject)")),
                Arguments.of("{\"TlsPolicy\": [\"REQUIRE\"]}", Pattern.quote("Model validation failed "
                        + "(#/DeliveryOptions/TlsPolicy: expected type: String, found: JSONArray)")),
                Arguments.of("{\"TlsPolicy\": \"REQUIRE\", \"SharedPoolDeliveryMode\": \"x\"}", Pattern.quote(
                        "Model validation failed (#: extraneous key [SharedPoolDeliveryMode] is not permitted)")),
                Arguments.of("{\"Bogus\": \"x\"}",
                        Pattern.quote("Model validation failed (#: extraneous key [Bogus] is not permitted)")),
                Arguments.of("{\"SendingPoolName\": \"<pool>\"}", "SendingPool <<pool>> doesn't exist" + sdkCall),
                Arguments.of("{\"TlsPolicy\": \"REQUIRED\"}", "1 validation error detected: Value at '[A-Za-z.]+' "
                        + "failed to satisfy constraint: Member must satisfy enum value set: \\[OPTIONAL, REQUIRE\\]"
                        + sdkCall));
    }

    @Test
    void failedUpdatesLeaveTheDeliveryOptionsTheSetHadBefore() {
        String setName = stackName + "-tls";
        String pool = stackName + "-no-such-pool";
        CfnStackWaits.createStack(cfn, stackName, configurationSetTemplate("""
                {"Name": "%s", "DeliveryOptions": {"TlsPolicy": "REQUIRE", "MaxDeliverySeconds": 300}}
                """.formatted(setName)), "CREATE_COMPLETE");

        updateWithDependentFailure("""
                {"Name": "%s", "DeliveryOptions": {"TlsPolicy": "OPTIONAL", "MaxDeliverySeconds": 600}}
                """.formatted(setName));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertRequireWithMaxDeliverySeconds300(setName);

        cfn.updateStack(request -> request.stackName(stackName).templateBody(configurationSetTemplate("""
                {"Name": "%s", "DeliveryOptions": {"TlsPolicy": "BOGUS"}}
                """.formatted(setName))));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("Model validation failed (#/DeliveryOptions/TlsPolicy: failed validation constraint for keyword "
                + "[pattern])", CfnStackWaits.failedResourceReason(stackName));
        assertEquals("The following resource(s) failed to update: [ConfigurationSet].",
                stackReason("UPDATE_ROLLBACK_IN_PROGRESS"));
        assertRequireWithMaxDeliverySeconds300(setName);

        cfn.updateStack(request -> request.stackName(stackName).templateBody(configurationSetTemplate("""
                {"Name": "%s", "DeliveryOptions": {"TlsPolicy": "OPTIONAL", "SendingPoolName": "%s"}}
                """.formatted(setName, pool))));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
        String failure = CfnStackWaits.failedResourceReason(stackName);
        assertTrue(failure.matches(Pattern.quote("SendingPool <" + pool + "> doesn't exist") + " \\(Service: SesV2, "
                + "Status Code: 400, Request ID: [0-9a-f-]{36}\\) \\(SDK Attempt Count: 1\\)"), failure);
        assertRequireWithMaxDeliverySeconds300(setName);
    }

    @Test
    void conditionalDeliveryOptionsFollowTheirCondition() {
        String setName = stackName + "-tls";
        String template = """
                {
                  "Parameters": {"Strict": {"Type": "String", "AllowedValues": ["true", "false"]}},
                  "Conditions": {"IsStrict": {"Fn::Equals": [{"Ref": "Strict"}, "true"]}},
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": {
                        "Name": "%s",
                        "DeliveryOptions": {"Fn::If": ["IsStrict", {"TlsPolicy": "REQUIRE"}, {"Ref": "AWS::NoValue"}]}
                      }
                    }
                  }
                }
                """.formatted(setName);

        cfn.createStack(request -> request.stackName(stackName).templateBody(template)
                .parameters(Parameter.builder().parameterKey("Strict").parameterValue("true").build()));
        CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");
        assertEquals(TlsPolicy.REQUIRE, deliveryOptions(setName).tlsPolicy());

        cfn.updateStack(request -> request.stackName(stackName).templateBody(template)
                .parameters(Parameter.builder().parameterKey("Strict").parameterValue("false").build()));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");
        assertNoDeliveryOption(setName);
    }

    @Test
    void tagsAreSetOnCreateAndDrivenToTheTemplateByEachUpdate() {
        String setName = stackName + "-tags";

        CfnStackWaits.createStack(cfn, stackName, configurationSetTemplate(tagged(setName,
                "{\"Key\": \"team\", \"Value\": \"mail\"}, {\"Key\": \"env\", \"Value\": \"dev\"}")), "CREATE_COMPLETE");
        assertEquals(Map.of("team", "mail", "env", "dev"), tags(setName));

        CfnStackWaits.updateStack(cfn, stackName, configurationSetTemplate(tagged(setName,
                "{\"Key\": \"team\", \"Value\": \"mail\"}, {\"Key\": \"env\", \"Value\": \"dev\"}, "
                        + "{\"Key\": \"owner\", \"Value\": \"ale\"}")), "UPDATE_COMPLETE");
        assertEquals(Map.of("team", "mail", "env", "dev", "owner", "ale"), tags(setName));

        CfnStackWaits.updateStack(cfn, stackName, configurationSetTemplate(tagged(setName,
                "{\"Key\": \"team\", \"Value\": \"mail\"}, {\"Key\": \"env\", \"Value\": \"prod\"}, "
                        + "{\"Key\": \"owner\", \"Value\": \"ale\"}")), "UPDATE_COMPLETE");
        assertEquals(Map.of("team", "mail", "env", "prod", "owner", "ale"), tags(setName));

        CfnStackWaits.updateStack(cfn, stackName, configurationSetTemplate(tagged(setName,
                "{\"Key\": \"env\", \"Value\": \"prod\"}, {\"Key\": \"owner\", \"Value\": \"ale\"}")), "UPDATE_COMPLETE");
        assertEquals(Map.of("env", "prod", "owner", "ale"), tags(setName));

        CfnStackWaits.updateStack(cfn, stackName,
                configurationSetTemplate("{\"Name\": \"" + setName + "\"}"), "UPDATE_COMPLETE");
        assertEquals(Map.of(), tags(setName));
    }

    @Test
    void aTagKeyGivenTwiceTakesItsLastValue() {
        String setName = stackName + "-tags";

        CfnStackWaits.createStack(cfn, stackName, configurationSetTemplate(tagged(setName,
                "{\"Key\": \"team\", \"Value\": \"a\"}, {\"Key\": \"team\", \"Value\": \"b\"}")), "CREATE_COMPLETE");

        assertEquals(Map.of("team", "b"), tags(setName));
    }

    @ParameterizedTest
    @MethodSource("refusedTags")
    void tagsAwsRefusesFailTheCreateWithItsMessage(String tags, String reason) {
        String setName = stackName + "-tags";
        cfn.createStack(request -> request.stackName(stackName).templateBody(configurationSetTemplate(
                "{\"Name\": \"" + setName + "\", \"Tags\": " + tags + "}")));

        assertEquals(reason, refusedCreateReason(setName));
    }

    static Stream<Arguments> refusedTags() {
        String reserved = "aws: prefixed tag key names are not allowed for external use.";
        return Stream.of(
                Arguments.of("[{\"Key\": \"aws:reserved\", \"Value\": \"x\"}]", reserved),
                Arguments.of("[{\"Key\": \"AWS:x\", \"Value\": \"x\"}]", reserved),
                Arguments.of("[{\"Key\": \"Aws:x\", \"Value\": \"x\"}]", reserved),
                Arguments.of("[{\"Key\": \"" + "k".repeat(129) + "\", \"Value\": \"x\"}]",
                        "Model validation failed (#/Tags/0/Key: expected maxLength: 128, actual: 129)"),
                Arguments.of("[" + SesConfigurationSetViolations.numberedTags(51) + "]",
                        "Model validation failed (#/Tags: expected maximum item count: 50, found: 51)"),
                Arguments.of("[{\"Value\": \"x\"}]", "Model validation failed (#/Tags/0: required key [Key] not found)"),
                Arguments.of("[{\"Key\": \"team\"}]",
                        "Model validation failed (#/Tags/0: required key [Value] not found)"),
                Arguments.of("[{\"Key\": \"team\", \"Value\": {\"Ref\": \"AWS::NoValue\"}}]",
                        "Model validation failed (#/Tags/0: required key [Value] not found)"),
                Arguments.of("[{\"Key\": \"team\", \"Value\": \"x\", \"Extra\": \"y\"}]",
                        "Model validation failed (#: extraneous key [Extra] is not permitted)"),
                Arguments.of("\"team\"", "Model validation failed (#/Tags: expected type: JSONArray, found: String)"),
                Arguments.of("{\"Key\": \"team\", \"Value\": \"mail\"}",
                        "Model validation failed (#/Tags: expected type: JSONArray, found: JSONObject)"),
                Arguments.of("[\"team\"]", "Model validation failed (#/Tags/0: expected type: JSONObject, found: String)"),
                Arguments.of("[{\"Key\": {\"Name\": \"team\"}, \"Value\": \"x\"}]",
                        "Model validation failed (#/Tags/0/Key: expected type: String, found: JSONObject)"));
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.services.cloudformation.SesConfigurationSetViolations#severalViolations")
    void severalViolationsFailTheCreateAsTheHandlerReportsThem(String members, String reason) {
        String setName = stackName + "-many";
        cfn.createStack(request -> request.stackName(stackName).templateBody(configurationSetTemplate(
                "{\"Name\": \"" + setName + "\", " + SesConfigurationSetViolations.members(members) + "}")));

        assertEquals(reason, refusedCreateReason(setName));
    }

    @Test
    void failedUpdatesLeaveTheTagsTheSetHadBefore() {
        String setName = stackName + "-tags";
        String teamAndEnv = "{\"Key\": \"team\", \"Value\": \"mail\"}, {\"Key\": \"env\", \"Value\": \"dev\"}";
        CfnStackWaits.createStack(cfn, stackName, configurationSetTemplate(tagged(setName, teamAndEnv)), "CREATE_COMPLETE");

        updateWithDependentFailure(tagged(setName, "{\"Key\": \"team\", \"Value\": \"mail\"}, "
                + "{\"Key\": \"env\", \"Value\": \"prod\"}, {\"Key\": \"owner\", \"Value\": \"ale\"}"));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals(Map.of("team", "mail", "env", "dev"), tags(setName));

        cfn.updateStack(request -> request.stackName(stackName).templateBody(configurationSetTemplate(tagged(setName,
                "{\"Key\": \"team\", \"Value\": \"mail\"}, {\"Key\": \"aws:reserved\", \"Value\": \"x\"}"))));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("aws: prefixed tag key names are not allowed for external use.",
                CfnStackWaits.failedResourceReason(stackName));
        assertEquals("The following resource(s) failed to update: [ConfigurationSet].",
                stackReason("UPDATE_ROLLBACK_IN_PROGRESS"));
        assertEquals(Map.of("team", "mail", "env", "dev"), tags(setName));

        cfn.updateStack(request -> request.stackName(stackName).templateBody(configurationSetTemplate(
                tagged(setName, SesConfigurationSetViolations.numberedTags(51)))));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("Model validation failed (#/Tags: expected maximum item count: 50, found: 51)",
                CfnStackWaits.failedResourceReason(stackName));
        assertEquals(Map.of("team", "mail", "env", "dev"), tags(setName));
    }

    @ParameterizedTest
    @MethodSource("updatesOfADeletedSet")
    void anUpdateOfASetDeletedOutsideTheStackFailsAsNotFoundAndLeavesItGone(String deliveryOptions, String tags) {
        String setName = stackName + "-gone";
        CfnStackWaits.createStack(cfn, stackName, configurationSetTemplate("""
                {"Name": "%s", "DeliveryOptions": {"TlsPolicy": "REQUIRE"}, "Tags": [{"Key": "team", "Value": "mail"}]}
                """.formatted(setName)), "CREATE_COMPLETE");
        ses.deleteConfigurationSet(request -> request.configurationSetName(setName));

        cfn.updateStack(request -> request.stackName(stackName).templateBody(configurationSetTemplate("""
                {"Name": "%s", "DeliveryOptions": %s, "Tags": %s}
                """.formatted(setName, deliveryOptions, tags))));

        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_ROLLBACK_COMPLETE");
        assertEquals("Resource of type 'AWS::SES::ConfigurationSet' with identifier '" + setName + "' was not found.",
                CfnStackWaits.failedResourceReason(stackName));
        assertTrue(hasEvent("ConfigurationSet", "UPDATE_FAILED"));
        assertEquals("The following resource(s) failed to update: [ConfigurationSet].",
                stackReason("UPDATE_ROLLBACK_IN_PROGRESS"));
        assertThrows(NotFoundException.class,
                () -> ses.getConfigurationSet(request -> request.configurationSetName(setName)));
    }

    static Stream<Arguments> updatesOfADeletedSet() {
        return Stream.of(
                Arguments.of("{\"TlsPolicy\": \"OPTIONAL\"}", "[{\"Key\": \"team\", \"Value\": \"mail\"}]"),
                Arguments.of("{\"TlsPolicy\": \"REQUIRE\"}",
                        "[{\"Key\": \"team\", \"Value\": \"mail\"}, {\"Key\": \"env\", \"Value\": \"dev\"}]"));
    }

    @Test
    void conditionalTagsFollowTheirCondition() {
        String setName = stackName + "-tags";
        String template = """
                {
                  "Parameters": {"Tagged": {"Type": "String", "AllowedValues": ["true", "false"]}},
                  "Conditions": {"IsTagged": {"Fn::Equals": [{"Ref": "Tagged"}, "true"]}},
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": {
                        "Name": "%s",
                        "Tags": {"Fn::If": ["IsTagged",
                          [{"Key": "team", "Value": "mail"}, {"Key": "stack", "Value": {"Ref": "AWS::StackName"}}],
                          {"Ref": "AWS::NoValue"}]}
                      }
                    }
                  }
                }
                """.formatted(setName);

        cfn.createStack(request -> request.stackName(stackName).templateBody(template)
                .parameters(Parameter.builder().parameterKey("Tagged").parameterValue("true").build()));
        CfnStackWaits.awaitStatus(cfn, stackName, "CREATE_COMPLETE");
        assertEquals(Map.of("team", "mail", "stack", stackName), tags(setName));

        cfn.updateStack(request -> request.stackName(stackName).templateBody(template)
                .parameters(Parameter.builder().parameterKey("Tagged").parameterValue("false").build()));
        CfnStackWaits.awaitStatus(cfn, stackName, "UPDATE_COMPLETE");
        assertEquals(Map.of(), tags(setName));
    }

    /**
     * The set's tags other than CloudFormation's {@code aws:} system tags, as GetConfigurationSet and
     * ListTagsForResource both return them.
     */
    private Map<String, String> tags(String setName) {
        List<Tag> read = ses.getConfigurationSet(request -> request.configurationSetName(setName)).tags();
        List<Tag> listed = ses.listTagsForResource(request -> request.resourceArn(
                "arn:aws:ses:us-east-1:000000000000:configuration-set/" + setName)).tags();
        Map<String, String> tags = templateTags(read);
        assertEquals(tags, templateTags(listed));
        return tags;
    }

    private static Map<String, String> templateTags(List<Tag> tags) {
        return tags.stream().filter(tag -> !tag.key().startsWith("aws:"))
                .collect(Collectors.toMap(Tag::key, Tag::value));
    }

    private static String tagged(String setName, String tags) {
        return "{\"Name\": \"" + setName + "\", \"Tags\": [" + tags + "]}";
    }

    /**
     * The reason the stack's create failed with, once it has rolled back as AWS rolls back a create its
     * set's handler refused, leaving no set.
     */
    private String refusedCreateReason(String setName) {
        CfnStackWaits.awaitStatus(cfn, stackName, "ROLLBACK_COMPLETE");
        assertTrue(hasEvent("ConfigurationSet", "CREATE_FAILED"));
        assertEquals("The following resource(s) failed to create: [ConfigurationSet]. Rollback requested by user.",
                stackReason("ROLLBACK_IN_PROGRESS"));
        assertThrows(NotFoundException.class,
                () -> ses.getConfigurationSet(request -> request.configurationSetName(setName)));
        return CfnStackWaits.failedResourceReason(stackName);
    }

    private void assertRequireWithMaxDeliverySeconds300(String setName) {
        DeliveryOptions options = deliveryOptions(setName);
        assertEquals(TlsPolicy.REQUIRE, options.tlsPolicy());
        assertEquals(300L, options.maxDeliverySeconds());
        assertNull(options.sendingPoolName());
    }

    /** No delivery option set, whether the read leaves DeliveryOptions out or, as AWS does, answers {}. */
    private void assertNoDeliveryOption(String setName) {
        DeliveryOptions options = deliveryOptions(setName);
        if (options != null) {
            assertNull(options.tlsPolicy());
            assertNull(options.sendingPoolName());
            assertNull(options.maxDeliverySeconds());
        }
    }

    private boolean hasEvent(String logicalId, String status) {
        return cfn.describeStackEvents(request -> request.stackName(stackName)).stackEvents().stream()
                .anyMatch(event -> logicalId.equals(event.logicalResourceId())
                        && status.equals(event.resourceStatusAsString()));
    }

    /** The reason on the stack's own newest event with {@code status}. */
    private String stackReason(String status) {
        return cfn.describeStackEvents(request -> request.stackName(stackName)).stackEvents().stream()
                .filter(event -> stackName.equals(event.logicalResourceId())
                        && status.equals(event.resourceStatusAsString()))
                .map(StackEvent::resourceStatusReason)
                .findFirst().orElse(null);
    }

    private DeliveryOptions deliveryOptions(String setName) {
        return ses.getConfigurationSet(request -> request.configurationSetName(setName)).deliveryOptions();
    }

    private static String configurationSetTemplate(String properties) {
        return """
                {
                  "Resources": {
                    "ConfigurationSet": {"Type": "AWS::SES::ConfigurationSet", "Properties": %s}
                  },
                  "Outputs": {"ConfigurationSetRef": {"Value": {"Ref": "ConfigurationSet"}}}
                }
                """.formatted(properties);
    }

    private String createUnnamedConfigurationSet() {
        return CfnStackWaits.createStack(cfn, stackName, configurationSetTemplate("{}"), "CREATE_COMPLETE")
                .outputs().getFirst().outputValue();
    }

    private void updateWithDependentFailure(String configurationSetProperties) {
        String updatedTemplate = """
                {
                  "Resources": {
                    "ConfigurationSet": {
                      "Type": "AWS::SES::ConfigurationSet",
                      "Properties": %s
                    },
                    "BadSecret": {
                      "Type": "AWS::SecretsManager::Secret",
                      "Properties": {
                        "SecretString": {"Ref": "ConfigurationSet"},
                        "GenerateSecretString": {"PasswordLength": 8}
                      }
                    }
                  },
                  "Outputs": {"ConfigurationSetRef": {"Value": {"Ref": "ConfigurationSet"}}}
                }
                """.formatted(configurationSetProperties);
        cfn.updateStack(request -> request.stackName(stackName).templateBody(updatedTemplate));
    }

    private boolean stackIsGone() {
        try {
            return cfn.describeStacks(request -> request.stackName(stackName)).stacks().isEmpty();
        } catch (CloudFormationException expected) {
            return expected.statusCode() == 400;
        }
    }
}
