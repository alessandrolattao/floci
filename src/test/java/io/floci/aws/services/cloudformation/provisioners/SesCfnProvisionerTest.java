package io.floci.aws.services.cloudformation.provisioners;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.SesConfigurationSetViolations;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ses.SesConfigurationSetService;
import io.floci.aws.services.ses.SesIdentityService;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.DeliveryOptions;
import io.floci.aws.services.ses.model.Identity;
import io.floci.aws.services.ses.model.Tag;
import org.junit.jupiter.api.Test;
import org.junit.jupiter.params.ParameterizedTest;
import org.junit.jupiter.params.provider.CsvSource;
import org.junit.jupiter.params.provider.MethodSource;
import org.junit.jupiter.params.provider.ValueSource;
import org.mockito.ArgumentCaptor;

import java.util.HashMap;
import java.util.List;
import java.util.Map;
import java.util.Optional;

import static org.junit.jupiter.api.Assertions.assertDoesNotThrow;
import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertNotEquals;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.ArgumentMatchers.any;
import static org.mockito.ArgumentMatchers.anyString;
import static org.mockito.ArgumentMatchers.argThat;
import static org.mockito.ArgumentMatchers.eq;
import static org.mockito.ArgumentMatchers.isNull;
import static org.mockito.Mockito.doThrow;
import static org.mockito.Mockito.mock;
import static org.mockito.Mockito.never;
import static org.mockito.Mockito.times;
import static org.mockito.Mockito.verify;
import static org.mockito.Mockito.when;

class SesCfnProvisionerTest {

    private static final String CONFIGURATION_SET_ARN = "arn:aws:ses:us-east-1:000000000000:configuration-set/delivery";
    private static final String TAGGED_PROPERTIES = """
            {"Name": "delivery", "Tags": [{"Key": "team", "Value": "mail"}, {"Key": "env", "Value": "dev"}]}
            """;

    private final ObjectMapper mapper = new ObjectMapper();
    private final SesService ses = mock(SesService.class);
    private final SesIdentityService identities = mock(SesIdentityService.class);
    private final SesConfigurationSetService configurationSets = mock(SesConfigurationSetService.class);
    private final SesCfnProvisioner provisioner = new SesCfnProvisioner(ses, identities, configurationSets);

    @Test
    void domainCreationSetsRefAndAllDkimDnsAttributes() throws Exception {
        Identity identity = domain("example.com");
        when(ses.createEmailIdentity(eq("example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();

        provisioner.provision(resource, props("{\"EmailIdentity\":\"example.com\"}"), context(null));

        assertEquals("example.com", resource.getPhysicalId());
        for (int index = 1; index <= 3; index++) {
            String token = "token" + index;
            assertEquals(token + "._domainkey.example.com",
                    resource.getAttributes().get("DkimDNSTokenName" + index));
            assertEquals(token + ".dkim.amazonses.com",
                    resource.getAttributes().get("DkimDNSTokenValue" + index));
        }
    }

    @Test
    void updateReconcilesOptionsAndTagsWithoutCreatingAgain() throws Exception {
        Identity identity = domain("example.com");
        identity.setConfigurationSetName("old");
        identity.setFeedbackForwardingEnabled(true);
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1")))
                .thenReturn(List.of(new Tag("removed", "old"), new Tag("changed", "old"),
                        new Tag("external", "keep")));
        StackResource resource = resource();
        resource.getAttributes().put("__FlociSesManagedTags", """
                [{"Key":"removed","Value":"old"},{"Key":"changed","Value":"old"}]
                """);
        JsonNode props = props("""
                {"EmailIdentity":"example.com",
                 "ConfigurationSetAttributes":{"ConfigurationSetName":"new"},
                 "DkimSigningAttributes":{"NextSigningKeyLength":"RSA_1024_BIT"},
                 "DkimAttributes":{"SigningEnabled":false},
                 "MailFromAttributes":{"MailFromDomain":"mail.example.com",
                                       "BehaviorOnMxFailure":"REJECT_MESSAGE"},
                 "FeedbackAttributes":{"EmailForwardingEnabled":false},
                 "Tags":[{"Key":"changed","Value":"new"}]}
                """);

        provisioner.provision(resource, props, context("example.com"));

        assertTrue(provisioner.retainsFailedUpdateState(resource));
        verify(ses, never()).createEmailIdentity(anyString(), any(), any(), anyString());
        verify(ses).setEmailIdentityConfigurationSet("example.com", "new", "us-east-1");
        verify(identities).putDkimSigningAttributes("example.com", "AWS_SES", null,
                "RSA_1024_BIT", "us-east-1");
        verify(identities).setDkimAttributes("example.com", false, "us-east-1");
        verify(identities).setMailFromDomain("example.com", "mail.example.com",
                "RejectMessage", "us-east-1");
        verify(identities).setFeedbackForwardingEnabled("example.com", false, "us-east-1");
        String arn = "arn:aws:ses:us-east-1:000000000000:identity/example.com";
        verify(ses).untagResource(arn, "us-east-1", List.of("removed"));
        verify(ses).tagResource(arn, "us-east-1", List.of(new Tag("changed", "new")));
    }

    @Test
    void failedRollbackKeepsTheOriginalSnapshotForAnotherFailedUpdate() throws Exception {
        Identity identity = domain("example.com");
        identity.setTags(List.of(new Tag("purpose", "original")));
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(identity.getTags());
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        String managedTags = "[{\"Key\":\"purpose\",\"Value\":\"original\"}]";
        resource.getAttributes().put("__FlociSesManagedTags", managedTags);
        JsonNode firstAttempt = props("""
                {"EmailIdentity":"example.com",
                 "FeedbackAttributes":{"EmailForwardingEnabled":false},
                 "Tags":[{"Key":"purpose","Value":"first-attempt"}]}
                """);
        provisioner.provision(resource, firstAttempt, context("example.com"));
        identity.setFeedbackForwardingEnabled(false);
        identity.setTags(List.of(new Tag("purpose", "first-attempt")));
        doThrow(new AwsException("ServiceUnavailableException", "temporary restore failure", 503))
                .doAnswer(call -> {
                    Identity restoredIdentity = call.getArgument(0);
                    identity.setFeedbackForwardingEnabled(restoredIdentity.isFeedbackForwardingEnabled());
                    identity.setTags(restoredIdentity.getTags());
                    identity.setDkimTokens(restoredIdentity.getDkimTokens());
                    return null;
                }).when(identities).save(any(Identity.class), eq("us-east-1"));

        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        provisioner.provision(resource, props("""
                {"EmailIdentity":"example.com",
                 "FeedbackAttributes":{"EmailForwardingEnabled":false},
                 "Tags":[{"Key":"purpose","Value":"second-attempt"}]}
                """), context("example.com"));
        assertTrue(provisioner.rollbackUpdate(resource));

        ArgumentCaptor<Identity> restored = ArgumentCaptor.forClass(Identity.class);
        verify(identities, times(3)).save(restored.capture(), eq("us-east-1"));
        Identity recovered = restored.getValue();
        assertTrue(recovered.isFeedbackForwardingEnabled());
        assertEquals(List.of(new Tag("purpose", "original")), recovered.getTags());
        assertEquals(List.of("token1", "token2", "token3"), recovered.getDkimTokens());
        assertEquals("token1.dkim.amazonses.com", resource.getAttributes().get("DkimDNSTokenValue1"));
        assertEquals(managedTags, resource.getAttributes().get("__FlociSesManagedTags"));
        assertFalse(provisioner.retainsFailedUpdateState(resource));
    }

    @Test
    void failedSnapshotRestoreRejectsReplacementBeforeCreatingAnotherIdentity() throws Exception {
        Identity identity = domain("example.com");
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        provisioner.provision(resource, props("""
                {"EmailIdentity":"example.com",
                 "FeedbackAttributes":{"EmailForwardingEnabled":false}}
                """), context("example.com"));
        doThrow(new AwsException("ServiceUnavailableException", "restore unavailable", 503))
                .when(identities).save(any(Identity.class), eq("us-east-1"));
        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));

        assertThrows(IllegalStateException.class, () -> provisioner.provision(resource,
                props("{\"EmailIdentity\":\"other.example.com\"}"), context("example.com")));

        verify(ses, never()).createEmailIdentity(anyString(), any(), any(), anyString());
        verify(ses, never()).deleteIdentity(anyString(), anyString());
        assertEquals("example.com", resource.getPhysicalId());
        assertTrue(provisioner.retainsFailedUpdateState(resource));
    }

    @Test
    void committedCleanupCannotDiscardAnUnrestoredIdentitySnapshot() throws Exception {
        Identity identity = domain("example.com");
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        provisioner.provision(resource, props("""
                {"EmailIdentity":"example.com",
                 "FeedbackAttributes":{"EmailForwardingEnabled":false}}
                """), context("example.com"));
        doThrow(new AwsException("ServiceUnavailableException", "restore unavailable", 503))
                .when(identities).save(any(Identity.class), eq("us-east-1"));
        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));
        resource.setStatus("UPDATE_FAILED");

        assertThrows(AwsException.class, () -> provisioner.completeUpdate(resource));

        assertTrue(provisioner.retainsFailedUpdateState(resource));
        verify(ses, never()).deleteIdentity(anyString(), anyString());
    }

    @Test
    void deletingAfterFailedRollbackKeepsTheSnapshotUntilTheIdentityIsDeleted() throws Exception {
        Identity identity = domain("example.com");
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        provisioner.provision(resource, props("""
                {"EmailIdentity":"example.com",
                 "FeedbackAttributes":{"EmailForwardingEnabled":false}}
                """), context("example.com"));
        doThrow(new AwsException("ServiceUnavailableException", "restore unavailable", 503))
                .when(identities).save(any(Identity.class), eq("us-east-1"));
        assertThrows(IllegalStateException.class, () -> provisioner.rollbackUpdate(resource));
        resource.setStatus("UPDATE_FAILED");

        assertFalse(provisioner.completeDeleteCleanup(resource).applicable());
        provisioner.clearDeleteCleanup(resource);
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        doThrow(new AwsException("ServiceUnavailableException", "temporary delete failure", 503))
                .doNothing().when(ses).deleteIdentity("example.com", "us-east-1");
        assertThrows(AwsException.class, () -> provisioner.delete(resource, "us-east-1"));
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        provisioner.delete(resource, "us-east-1");
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        verify(ses, times(2)).deleteIdentity("example.com", "us-east-1");
    }

    @Test
    void restoredReplacementUsesTheRestoredPhysicalIdForTheNextUpdate() throws Exception {
        Identity original = domain("example.com");
        Identity replacement = domain("other.example.com");
        when(ses.createEmailIdentity(eq("other.example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(replacement);
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(original);
        when(identities.getIdentityVerificationAttributes("other.example.com", "us-east-1"))
                .thenReturn(replacement);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        provisioner.provision(resource, props("{\"EmailIdentity\":\"other.example.com\"}"),
                context("example.com"));

        provisioner.provision(resource, props("{\"EmailIdentity\":\"example.com\"}"),
                context("other.example.com"));

        verify(ses).deleteIdentity("other.example.com", "us-east-1");
        verify(ses, never()).createEmailIdentity(eq("example.com"), any(), any(), anyString());
        assertEquals("example.com", resource.getPhysicalId());
        assertEquals("token1._domainkey.example.com", resource.getAttributes().get("DkimDNSTokenName1"));
    }

    @Test
    void changedIdentityCreatesReplacementWithoutDeletingPriorEntity() throws Exception {
        Identity identity = domain("other.example.com");
        when(ses.createEmailIdentity(eq("other.example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        when(identities.getIdentityVerificationAttributes("other.example.com", "us-east-1"))
                .thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        String previousTags = "[{\"Key\":\"previous\",\"Value\":\"old\"}]";
        resource.getAttributes().put("__FlociSesManagedTags", previousTags);

        provisioner.provision(resource, props("{\"EmailIdentity\":\"other.example.com\"}"),
                context("example.com"));

        assertEquals("other.example.com", resource.getPhysicalId());
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        verify(ses, never()).deleteIdentity("example.com", "us-east-1");
        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals("example.com", resource.getPhysicalId());
        assertEquals(previousTags, resource.getAttributes().get("__FlociSesManagedTags"));
        verify(ses).deleteIdentity("other.example.com", "us-east-1");
    }

    @Test
    void unsupportedByodkimFailsBeforeCreatingAnIdentity() throws Exception {
        JsonNode props = props("""
                {"EmailIdentity":"example.com",
                 "DkimSigningAttributes":{"DomainSigningSelector":"selector",
                                          "DomainSigningPrivateKey":"secret"}}
                """);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource(), props, context(null)));

        assertEquals("ValidationError", failure.getErrorCode());
        assertTrue(failure.getMessage().contains("BYODKIM"));
        verify(ses, never()).createEmailIdentity(anyString(), any(), any(), anyString());
    }

    @Test
    void failedPostCreateConfigurationRemovesTheNewIdentity() throws Exception {
        Identity identity = domain("example.com");
        when(ses.createEmailIdentity(eq("example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        doThrow(new AwsException("BadRequestException", "MAIL FROM rejected", 400))
                .when(identities).setMailFromDomain("example.com", "mail.example.com",
                        "UseDefaultValue", "us-east-1");
        JsonNode props = props("""
                {"EmailIdentity":"example.com",
                 "MailFromAttributes":{"MailFromDomain":"mail.example.com"}}
                """);

        assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, context(null)));

        verify(ses).deleteIdentity("example.com", "us-east-1");
    }

    @Test
    void failedPostCreateReadRemovesTheNewIdentity() throws Exception {
        Identity identity = domain("example.com");
        when(ses.createEmailIdentity(eq("example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1"))
                .thenThrow(new AwsException("ServiceUnavailableException", "temporary", 503));
        StackResource resource = resource();

        assertThrows(AwsException.class, () -> provisioner.provision(resource,
                props("{\"EmailIdentity\":\"example.com\"}"), context(null)));

        verify(ses).deleteIdentity("example.com", "us-east-1");
        assertNull(resource.getPhysicalId());
        assertTrue(resource.getAttributes().isEmpty());
    }

    @Test
    void failedReplacementReadRestoresPriorResourceMetadata() throws Exception {
        Identity identity = domain("other.example.com");
        when(ses.createEmailIdentity(eq("other.example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        when(identities.getIdentityVerificationAttributes("other.example.com", "us-east-1"))
                .thenThrow(new AwsException("ServiceUnavailableException", "temporary", 503));
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        resource.getAttributes().put("__FlociSesManagedTags", "old");

        assertThrows(AwsException.class, () -> provisioner.provision(resource,
                props("{\"EmailIdentity\":\"other.example.com\"}"), context("example.com")));

        verify(ses).deleteIdentity("other.example.com", "us-east-1");
        assertEquals("example.com", resource.getPhysicalId());
        assertEquals(Map.of("__FlociSesManagedTags", "old"), resource.getAttributes());
    }

    @Test
    void failedReplacementCleanupDoesNotRetainUnmutatedUpdateState() throws Exception {
        Identity identity = domain("other.example.com");
        when(ses.createEmailIdentity(eq("other.example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        when(identities.getIdentityVerificationAttributes("other.example.com", "us-east-1"))
                .thenThrow(new AwsException("ServiceUnavailableException", "temporary read failure", 503));
        doThrow(new AwsException("ServiceUnavailableException", "temporary delete failure", 503))
                .doNothing().when(ses).deleteIdentity("other.example.com", "us-east-1");
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        resource.getAttributes().put("DkimDNSTokenName1", "prior-token._domainkey.example.com");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource,
                props("{\"EmailIdentity\":\"other.example.com\"}"), context("example.com")));

        assertEquals(1, failure.getSuppressed().length);
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        assertEquals("example.com", resource.getPhysicalId());
        assertEquals("prior-token._domainkey.example.com", resource.getAttributes().get("DkimDNSTokenName1"));
        provisioner.delete(resource, "us-east-1");
        verify(ses, times(2)).deleteIdentity("other.example.com", "us-east-1");
        verify(ses).deleteIdentity("example.com", "us-east-1");
    }

    @Test
    void failedPostCreateCleanupRetainsIdentityForStackRollback() throws Exception {
        Identity identity = domain("example.com");
        when(ses.createEmailIdentity(eq("example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(identity);
        doThrow(new AwsException("BadRequestException", "MAIL FROM rejected", 400))
                .when(identities).setMailFromDomain("example.com", "mail.example.com",
                        "UseDefaultValue", "us-east-1");
        doThrow(new AwsException("ServiceUnavailableException", "temporary", 503))
                .doNothing().when(ses).deleteIdentity("example.com", "us-east-1");
        StackResource resource = resource();
        JsonNode props = props("""
                {"EmailIdentity":"example.com",
                 "MailFromAttributes":{"MailFromDomain":"mail.example.com"}}
                """);

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, props, context(null)));

        assertEquals(1, failure.getSuppressed().length);
        assertEquals("example.com", resource.getPhysicalId());
        assertEquals("true", resource.getAttributes().get(CfnRollback.ROLLBACK_OWNED_ATTR));
        provisioner.delete(resource, "us-east-1");
        verify(ses, times(2)).deleteIdentity("example.com", "us-east-1");
    }

    @Test
    void malformedOptionFailsBeforeCreatingAnIdentity() throws Exception {
        JsonNode props = props("""
                {"EmailIdentity":"example.com",
                 "FeedbackAttributes":{"EmailForwardingEnabled":"false"}}
                """);

        assertThrows(AwsException.class, () -> provisioner.provision(resource(), props, context(null)));
        verify(ses, never()).createEmailIdentity(anyString(), any(), any(), anyString());
    }

    @Test
    void aRecoveredUpdateSnapshotKeepsTheEnginesChangesOnTheRecordedContext() throws Exception {
        Identity identity = domain("example.com");
        when(identities.getIdentityVerificationAttributes("example.com", "us-east-1")).thenReturn(identity);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        resource.setPhysicalId("example.com");
        resource.getAttributes().put("__FlociSesUpdateSnapshot", "{\"managedTags\":\"[]\"}");
        ProvisionContext engineContext = CarriedChanges.withEngineStatement(context("example.com"));
        JsonNode desired = props("{\"EmailIdentity\":\"example.com\"}");

        ProvisionContext recorded = CarriedChanges.contextRecorded(
                () -> provisioner.provision(resource, desired, engineContext));

        assertSame(CarriedChanges.ENGINE_STATEMENT, recorded.changes("AWS::SES::EmailIdentity", null));
    }

    @Test
    void deleteDelegatesToSes() {
        provisioner.delete("AWS::SES::EmailIdentity", "example.com", "us-east-1");
        verify(ses).deleteIdentity("example.com", "us-east-1");
    }

    @Test
    void onlyFailedUpdatesWithPendingSnapshotsRequireRecovery() {
        StackResource resource = resource();
        resource.setStatus("UPDATE_FAILED");
        assertFalse(provisioner.requiresUpdateRecovery(resource));

        resource.getAttributes().put("__FlociSesUpdateSnapshot", "{\"managedTags\":\"[]\"}");
        assertTrue(provisioner.requiresUpdateRecovery(resource));

        resource.setStatus("UPDATE_COMPLETE");
        assertFalse(provisioner.requiresUpdateRecovery(resource));
    }

    @Test
    void recoveredReplacementFailureRetainsAttemptedResourceForRollbackWalker() {
        StackResource resource = resource();
        resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");

        assertTrue(provisioner.retainsFailedUpdateState(resource));

        resource.getAttributes().remove(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
        assertFalse(provisioner.retainsFailedUpdateState(resource));
    }

    @Test
    void failedDisplacedIdentityCleanupDoesNotReportStackDeleteSuccess() throws Exception {
        Identity replacement = domain("other.example.com");
        when(ses.createEmailIdentity(eq("other.example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(replacement);
        when(identities.getIdentityVerificationAttributes("other.example.com", "us-east-1"))
                .thenReturn(replacement);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        provisioner.provision(resource, props("{\"EmailIdentity\":\"other.example.com\"}"),
                context("example.com"));
        doThrow(new AwsException("ServiceUnavailableException", "temporary", 503))
                .when(ses).deleteIdentity("example.com", "us-east-1");

        assertThrows(AwsException.class, () -> provisioner.delete(resource, "us-east-1"));

        verify(ses, never()).deleteIdentity("other.example.com", "us-east-1");
    }

    @Test
    void exhaustedStackDeleteAbandonsEveryExhaustedIdentity() throws Exception {
        StackResource resource = resource();
        resource.setPhysicalId("current.example.com");
        resource.setUpdateReplacePolicy("Retain");
        resource.getAttributes().put("__FlociSesUpdateSnapshot", "{\"managedTags\":\"[]\"}");
        ReplacementCleanup.recordOrphan(resource, "orphan-one.example.com", resource.getResourceType(), "us-east-1");
        ReplacementCleanup.recordOrphan(resource, "orphan-two.example.com", resource.getResourceType(), "us-east-1");
        ReplacementCleanup.recordOrphan(resource, resource.getPhysicalId(), resource.getResourceType(), "us-east-1");
        doThrow(new AwsException("ServiceUnavailableException", "delete unavailable", 503))
                .when(ses).deleteIdentity("orphan-one.example.com", "us-east-1");
        doThrow(new AwsException("ServiceUnavailableException", "delete unavailable", 503))
                .when(ses).deleteIdentity("orphan-two.example.com", "us-east-1");

        for (int attempt = 1; attempt <= 3; attempt++) {
            UpdateCleanupResult failed = provisioner.completeDeleteCleanup(resource);
            assertFalse(failed.complete());
            assertEquals(attempt, failed.attempts());
        }
        provisioner.clearDeleteCleanup(resource);

        assertFalse(provisioner.hasReplacementUpdate(resource));
        assertNull(provisioner.updateCleanupPhysicalId(resource));
        assertFalse(provisioner.completeDeleteCleanup(resource).applicable());
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        provisioner.delete(resource, "us-east-1");
        assertFalse(provisioner.hasReplacementUpdate(resource));
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        verify(ses, times(3)).deleteIdentity("orphan-one.example.com", "us-east-1");
        verify(ses, times(3)).deleteIdentity("orphan-two.example.com", "us-east-1");
        verify(ses, times(1)).deleteIdentity("current.example.com", "us-east-1");
    }

    @Test
    void stackDeleteDoesNotRetryAnAlreadyExhaustedIdentity() throws Exception {
        StackResource resource = resource();
        resource.setPhysicalId("current.example.com");
        ReplacementCleanup.recordOrphan(resource, "reused.example.com", resource.getResourceType(), "us-east-1");
        for (int attempt = 0; attempt < 3; attempt++) {
            ReplacementCleanup.complete(resource, (type, id, region) -> {
                throw new IllegalStateException("historical delete unavailable");
            });
        }

        UpdateCleanupResult exhausted = provisioner.completeDeleteCleanup(resource);
        assertFalse(exhausted.complete());
        assertEquals(3, exhausted.attempts());
        assertThrows(AwsException.class, () -> provisioner.delete(resource, "us-east-1"));
        verify(ses, never()).deleteIdentity("reused.example.com", "us-east-1");
        verify(ses, never()).deleteIdentity("current.example.com", "us-east-1");

        provisioner.clearDeleteCleanup(resource);
        provisioner.delete(resource, "us-east-1");
        verify(ses, never()).deleteIdentity("reused.example.com", "us-east-1");
        verify(ses).deleteIdentity("current.example.com", "us-east-1");
    }

    @Test
    void stackDeleteKeepsCleanupEntriesWithAttemptsLeft() throws Exception {
        StackResource resource = resource();
        resource.setPhysicalId("current.example.com");
        resource.setUpdateReplacePolicy("Retain");
        resource.getAttributes().put("__FlociSesUpdateSnapshot", "{\"managedTags\":\"[]\"}");
        ReplacementCleanup.recordOrphan(resource, "exhausted.example.com", resource.getResourceType(), "us-east-1");
        for (int attempt = 0; attempt < 3; attempt++) {
            ReplacementCleanup.complete(resource, (type, id, region) -> {
                throw new IllegalStateException("historical delete unavailable");
            });
        }
        ReplacementCleanup.recordOrphan(resource, "pending.example.com", resource.getResourceType(), "us-east-1");

        provisioner.clearDeleteCleanup(resource);
        assertTrue(provisioner.hasReplacementUpdate(resource));
        assertEquals("pending.example.com", provisioner.updateCleanupPhysicalId(resource));
        assertTrue(provisioner.retainsFailedUpdateState(resource));
        assertTrue(provisioner.completeDeleteCleanup(resource).complete());
        verify(ses).deleteIdentity("pending.example.com", "us-east-1");
        verify(ses, never()).deleteIdentity("exhausted.example.com", "us-east-1");
        provisioner.delete(resource, "us-east-1");
        verify(ses).deleteIdentity("current.example.com", "us-east-1");
        assertFalse(provisioner.retainsFailedUpdateState(resource));
    }

    @Test
    void stackDeleteKeepsRetainedReplacementAndDeletesTheCurrentIdentity() throws Exception {
        Identity replacement = domain("other.example.com");
        when(ses.createEmailIdentity(eq("other.example.com"), isNull(), eq(List.of()), eq("us-east-1")))
                .thenReturn(replacement);
        when(identities.getIdentityVerificationAttributes("other.example.com", "us-east-1"))
                .thenReturn(replacement);
        when(ses.listResourceTags(anyString(), eq("us-east-1"))).thenReturn(List.of());
        StackResource resource = resource();
        resource.setUpdateReplacePolicy("Retain");
        provisioner.provision(resource, props("{\"EmailIdentity\":\"other.example.com\"}"),
                context("example.com"));

        assertTrue(provisioner.completeDeleteCleanup(resource).complete());
        provisioner.clearDeleteCleanup(resource);
        provisioner.delete(resource, "us-east-1");

        verify(ses, never()).deleteIdentity("example.com", "us-east-1");
        verify(ses).deleteIdentity("other.example.com", "us-east-1");
        assertFalse(provisioner.hasReplacementUpdate(resource));
    }

    @Test
    void createUsesNameAsRefAndDeletesTheBackingSet() throws Exception {
        StackResource resource = configurationSetResource(null);

        provisioner.provision(resource, props("{\"Name\":\"delivery\"}"), context(null));

        assertEquals("delivery", resource.getPhysicalId());
        verify(ses).createConfigurationSet(argThat(set -> "delivery".equals(set.getName())), eq("us-east-1"));
        provisioner.delete(resource, "us-east-1");
        verify(ses).deleteConfigurationSet("delivery", "us-east-1");
    }

    @Test
    void generatedNameRemainsStableOnAnInPlaceUpdate() throws Exception {
        StackResource resource = configurationSetResource(null);
        JsonNode properties = props("{}");
        provisioner.provision(resource, properties, context(null));
        String generated = resource.getPhysicalId();

        provisioner.provision(resource, properties, configurationSetUpdateContext(generated, properties));

        assertTrue(generated.startsWith("ses-stack-ConfigurationSet-"));
        assertTrue(generated.length() <= 64);
        assertEquals(generated, resource.getPhysicalId());
        verify(ses, times(1)).createConfigurationSet(any(ConfigurationSet.class), eq("us-east-1"));
    }

    @Test
    void declaringTheExistingGeneratedNameIsACustomNameThatCannotBeReplaced() throws Exception {
        StackResource resource = configurationSetResource(null);
        JsonNode previous = props("{}");
        provisioner.provision(resource, previous, context(null));
        String generated = resource.getPhysicalId();

        AwsException error = assertThrows(AwsException.class,
                () -> provisioner.provision(resource, props("{\"Name\":\"" + generated + "\"}"),
                        configurationSetUpdateContext(generated, previous)));

        assertTrue(error.getMessage().contains("custom-named resource requires replacing"));
        assertEquals(generated, resource.getPhysicalId());
        verify(ses, never()).deleteConfigurationSet(any(), any());
    }

    @Test
    void renameCreatesReplacementAndDeletesOldSetAfterCommit() throws Exception {
        StackResource resource = configurationSetResource("old");
        JsonNode previous = props("{\"Name\":\"old\"}");

        provisioner.provision(resource, props("{\"Name\":\"new\"}"),
                configurationSetUpdateContext("old", previous));

        assertEquals("new", resource.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(resource));
        verify(ses).createConfigurationSet(argThat(set -> "new".equals(set.getName())), eq("us-east-1"));
        assertTrue(provisioner.completeUpdate(resource).complete());
        verify(ses).deleteConfigurationSet("old", "us-east-1");
    }

    @Test
    void removingAnExplicitNameGeneratesAReplacement() throws Exception {
        StackResource resource = configurationSetResource("old");

        provisioner.provision(resource, props("{}"),
                configurationSetUpdateContext("old", props("{\"Name\":\"old\"}")));

        assertNotEquals("old", resource.getPhysicalId());
        assertTrue(resource.getPhysicalId().startsWith("ses-stack-ConfigurationSet-"));
        assertTrue(provisioner.hasReplacementUpdate(resource));
        provisioner.completeUpdate(resource);
        verify(ses).deleteConfigurationSet("old", "us-east-1");
    }

    @Test
    void assigningAnExplicitNameReplacesAndDeletesTheGeneratedSet() throws Exception {
        StackResource resource = configurationSetResource(null);
        JsonNode previous = props("{}");
        provisioner.provision(resource, previous, context(null));
        String generated = resource.getPhysicalId();

        provisioner.provision(resource, props("{\"Name\":\"named\"}"),
                configurationSetUpdateContext(generated, previous));

        assertEquals("named", resource.getPhysicalId());
        assertTrue(provisioner.hasReplacementUpdate(resource));
        assertTrue(provisioner.completeUpdate(resource).complete());
        verify(ses).deleteConfigurationSet(generated, "us-east-1");
    }

    @Test
    void assigningAnExplicitNameRollsBackToTheGeneratedSet() throws Exception {
        StackResource resource = configurationSetResource(null);
        JsonNode previous = props("{}");
        provisioner.provision(resource, previous, context(null));
        String generated = resource.getPhysicalId();

        provisioner.provision(resource, props("{\"Name\":\"named\"}"),
                configurationSetUpdateContext(generated, previous));

        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals(generated, resource.getPhysicalId());
        verify(ses).deleteConfigurationSet("named", "us-east-1");
        verify(ses, never()).deleteConfigurationSet(generated, "us-east-1");
    }

    @Test
    void failedStackUpdateRestoresOldRefAndDeletesOnlyTheNewSet() throws Exception {
        StackResource resource = configurationSetResource("old");

        provisioner.provision(resource, props("{\"Name\":\"new\"}"),
                configurationSetUpdateContext("old", props("{\"Name\":\"old\"}")));

        assertTrue(provisioner.rollbackUpdate(resource));
        assertEquals("old", resource.getPhysicalId());
        assertFalse(provisioner.hasReplacementUpdate(resource));
        verify(ses).deleteConfigurationSet("new", "us-east-1");
        verify(ses, never()).deleteConfigurationSet("old", "us-east-1");
    }

    @Test
    void retainPolicyLeavesDisplacedSetAndDeletesCurrentSet() throws Exception {
        StackResource resource = configurationSetResource("old");
        resource.setUpdateReplacePolicy("Retain");
        provisioner.provision(resource, props("{\"Name\":\"new\"}"),
                configurationSetUpdateContext("old", props("{\"Name\":\"old\"}")));

        provisioner.completeUpdate(resource);
        provisioner.delete(resource, "us-east-1");

        verify(ses, never()).deleteConfigurationSet("old", "us-east-1");
        verify(ses).deleteConfigurationSet("new", "us-east-1");
    }

    @Test
    void unsupportedOptionsFailBeforeCreation() throws Exception {
        StackResource resource = configurationSetResource(null);

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource,
                props("{\"Name\":\"delivery\",\"SendingOptions\":{\"SendingEnabled\":false}}"),
                context(null)));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(ses, never()).createConfigurationSet(any(ConfigurationSet.class), any());
    }

    @Test
    void createAppliesDeliveryOptionsThroughTheValidatedCreate() throws Exception {
        StackResource resource = configurationSetResource(null);

        provisioner.provision(resource, props("""
                {"Name": "delivery", "DeliveryOptions":
                  {"TlsPolicy": "REQUIRE", "SendingPoolName": "pool", "MaxDeliverySeconds": 600}}
                """), context(null));

        ArgumentCaptor<ConfigurationSet> created = ArgumentCaptor.forClass(ConfigurationSet.class);
        verify(ses).createConfigurationSet(created.capture(), eq("us-east-1"));
        DeliveryOptions options = created.getValue().getDeliveryOptions();
        assertEquals("REQUIRE", options.getTlsPolicy());
        assertEquals("pool", options.getSendingPoolName());
        assertEquals(600L, options.getMaxDeliverySeconds());
        assertNull(options.getSharedPoolDeliveryMode());
        verify(ses, never()).setConfigurationSetDeliveryOptions(any(), any(), any());
    }

    @Test
    void maxDeliverySecondsWrittenAsWholeNumberTextIsReadAsThatNumber() throws Exception {
        provisioner.provision(configurationSetResource(null), props("""
                {"Name": "delivery", "DeliveryOptions": {"MaxDeliverySeconds": "600"}}
                """), context(null));

        verify(ses).createConfigurationSet(
                argThat(set -> Long.valueOf(600).equals(set.getDeliveryOptions().getMaxDeliverySeconds())),
                eq("us-east-1"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "\"300\"   | 300", "\"+300\"  | 300", "\" 300\"  | 300", "\"450.5\" | 450", "450.5     | 450"})
    void maxDeliverySecondsCloudFormationReadsAsANumberIsSetAsItsWholeSeconds(String written, long set)
            throws Exception {
        provisioner.provision(configurationSetResource(null), props("""
                {"Name": "delivery", "DeliveryOptions": {"MaxDeliverySeconds": %s}}
                """.formatted(written)), context(null));

        verify(ses).createConfigurationSet(
                argThat(created -> Long.valueOf(set).equals(created.getDeliveryOptions().getMaxDeliverySeconds())),
                eq("us-east-1"));
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{\"TlsPolicy\": \"BOGUS\"}         | #/DeliveryOptions/TlsPolicy: failed validation constraint for keyword [pattern]",
        "{\"TlsPolicy\": 1}               | #/DeliveryOptions/TlsPolicy: failed validation constraint for keyword [pattern]",
        "{\"MaxDeliverySeconds\": 299}    | #/DeliveryOptions/MaxDeliverySeconds: failed validation constraint for keyword [minimum]",
        "{\"MaxDeliverySeconds\": 299.5}  | #/DeliveryOptions/MaxDeliverySeconds: failed validation constraint for keyword [minimum]",
        "{\"MaxDeliverySeconds\": 50401}  | #/DeliveryOptions/MaxDeliverySeconds: failed validation constraint for keyword [maximum]",
        "{\"MaxDeliverySeconds\": \"abc\"}  | #/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: String",
        "\"REQUIRE\"                       | #/DeliveryOptions: expected type: JSONObject, found: String",
        "[\"REQUIRE\"]                     | #/DeliveryOptions: expected type: JSONObject, found: JSONArray",
        "5                               | #/DeliveryOptions: expected type: JSONObject, found: String",
        "true                            | #/DeliveryOptions: expected type: JSONObject, found: String",
        "{\"MaxDeliverySeconds\": true}   | #/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: String",
        "{\"MaxDeliverySeconds\": {\"Seconds\": 300}} | #/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: JSONObject",
        "{\"MaxDeliverySeconds\": [300]}  | #/DeliveryOptions/MaxDeliverySeconds: expected type: Number, found: JSONArray",
        "{\"TlsPolicy\": {\"Value\": \"REQUIRE\"}} | #/DeliveryOptions/TlsPolicy: expected type: String, found: JSONObject",
        "{\"TlsPolicy\": [\"REQUIRE\"]}     | #/DeliveryOptions/TlsPolicy: expected type: String, found: JSONArray",
        "{\"TlsPolicy\": \"REQUIRE\", \"SharedPoolDeliveryMode\": \"x\"} | #: extraneous key [SharedPoolDeliveryMode] is not permitted",
        "{\"Bogus\": \"x\"}                 | #: extraneous key [Bogus] is not permitted"})
    void deliveryOptionsTheSchemaRefusesFailModelValidationBeforeCreation(String options, String violation)
            throws Exception {
        JsonNode properties = props("{\"Name\": \"delivery\", \"DeliveryOptions\": " + options + "}");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(configurationSetResource(null), properties, context(null)));

        assertEquals("InvalidRequest", failure.getErrorCode());
        assertEquals("Model validation failed (" + violation + ")", failure.getMessage());
        verify(ses, never()).createConfigurationSet(any(ConfigurationSet.class), any());
    }

    @Test
    void aTlsPolicyTheUnanchoredPatternTakesIsLeftToSes() throws Exception {
        provisioner.provision(configurationSetResource(null), props("""
                {"Name": "delivery", "DeliveryOptions": {"TlsPolicy": "REQUIRED"}}
                """), context(null));

        verify(ses).createConfigurationSet(
                argThat(created -> "REQUIRED".equals(created.getDeliveryOptions().getTlsPolicy())), eq("us-east-1"));
    }

    @Test
    void sesRefusalOfTheCreateCarriesTheSdkDescriptionOfTheCall() throws Exception {
        doThrow(new AwsException("BadRequestException", "SendingPool <missing> doesn't exist", 400))
                .when(ses).createConfigurationSet(any(ConfigurationSet.class), eq("us-east-1"));
        JsonNode properties = props("{\"Name\":\"delivery\",\"DeliveryOptions\":{\"SendingPoolName\":\"missing\"}}");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(configurationSetResource(null), properties, context(null)));

        assertEquals("BadRequestException", failure.getErrorCode());
        assertEquals(400, failure.getHttpStatus());
        assertTrue(failure.getMessage().matches("SendingPool <missing> doesn't exist \\(Service: SesV2, Status Code: 400, "
                + "Request ID: [0-9a-f-]{36}\\) \\(SDK Attempt Count: 1\\)"), failure.getMessage());
    }

    @Test
    void deliveryOptionsLeaveOutAnAwsNoValueMember() throws Exception {
        StackResource resource = configurationSetResource(null);

        provisioner.provision(resource, props("""
                {"Name": "delivery", "DeliveryOptions":
                  {"TlsPolicy": "REQUIRE", "SendingPoolName": {"Ref": "AWS::NoValue"}}}
                """), ProvisionContexts.standalone(null, null));

        ArgumentCaptor<ConfigurationSet> created = ArgumentCaptor.forClass(ConfigurationSet.class);
        verify(ses).createConfigurationSet(created.capture(), eq("us-east-1"));
        assertEquals("REQUIRE", created.getValue().getDeliveryOptions().getTlsPolicy());
        assertNull(created.getValue().getDeliveryOptions().getSendingPoolName());
    }

    @Test
    void inPlaceUpdateReplacesTheDeliveryOptionsWithoutCreatingAgain() throws Exception {
        StackResource resource = configurationSetResource("delivery");
        storedDeliveryOptions("delivery", "REQUIRE");

        provisioner.provision(resource, props("""
                {"Name": "delivery", "DeliveryOptions": {"TlsPolicy": "OPTIONAL"}}
                """), deliveryOptionsUpdateContext("REQUIRE"));

        assertEquals("delivery", resource.getPhysicalId());
        verify(ses).setConfigurationSetDeliveryOptions(eq("delivery"),
                argThat(options -> "OPTIONAL".equals(options.getTlsPolicy())), eq("us-east-1"));
        verify(ses, never()).createConfigurationSet(any(ConfigurationSet.class), any());
        assertFalse(provisioner.hasReplacementUpdate(resource));
    }

    @Test
    void updateThatDropsTheDeliveryOptionsClearsThem() throws Exception {
        StackResource resource = configurationSetResource("delivery");
        storedDeliveryOptions("delivery", "REQUIRE");

        provisioner.provision(resource, props("{\"Name\":\"delivery\"}"), deliveryOptionsUpdateContext("REQUIRE"));

        verify(ses).setConfigurationSetDeliveryOptions(eq("delivery"), isNull(), eq("us-east-1"));
    }

    @Test
    void updateToAnAwsNoValueDeliveryOptionsClearsThem() throws Exception {
        StackResource resource = configurationSetResource("delivery");
        storedDeliveryOptions("delivery", "REQUIRE");

        provisioner.provision(resource, props("""
                {"Name": "delivery", "DeliveryOptions": {"Ref": "AWS::NoValue"}}
                """), ProvisionContexts.standalone("delivery",
                props("{\"Name\":\"delivery\",\"DeliveryOptions\":{\"TlsPolicy\":\"REQUIRE\"}}")));

        verify(ses).setConfigurationSetDeliveryOptions(eq("delivery"), isNull(), eq("us-east-1"));
    }

    @Test
    void updateOfAStackThatNeverDeclaredDeliveryOptionsLeavesThemAlone() throws Exception {
        StackResource resource = configurationSetResource("delivery");
        storedDeliveryOptions("delivery", "REQUIRE");

        provisioner.provision(resource, props("{\"Name\":\"delivery\"}"), deliveryOptionsUpdateContext(null));

        verify(ses, never()).setConfigurationSetDeliveryOptions(any(), any(), any());
        verify(configurationSets, never()).find(any(), any());
    }

    @Test
    void rollbackPutsBackTheDeliveryOptionsAnInPlaceUpdateReplaced() throws Exception {
        StackResource resource = configurationSetResource("delivery");
        storedDeliveryOptions("delivery", "REQUIRE");
        provisioner.provision(resource, props("""
                {"Name": "delivery", "DeliveryOptions": {"TlsPolicy": "OPTIONAL"}}
                """), deliveryOptionsUpdateContext("REQUIRE"));

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(ses).setConfigurationSetDeliveryOptions(eq("delivery"),
                argThat(options -> options != null && "REQUIRE".equals(options.getTlsPolicy())), eq("us-east-1"));
        assertEquals("delivery", resource.getPhysicalId());
        verify(ses, never()).deleteConfigurationSet(any(), any());
    }

    @Test
    void rollbackOfAnUpdateThatAddedDeliveryOptionsClearsThem() throws Exception {
        StackResource resource = configurationSetResource("delivery");
        stored(new ConfigurationSet("delivery"));
        provisioner.provision(resource, props("""
                {"Name": "delivery", "DeliveryOptions": {"TlsPolicy": "REQUIRE"}}
                """), deliveryOptionsUpdateContext(null));

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(ses).setConfigurationSetDeliveryOptions(eq("delivery"), isNull(), eq("us-east-1"));
    }

    @Test
    void committedUpdateDropsTheDeliveryOptionsSnapshot() throws Exception {
        StackResource resource = configurationSetResource("delivery");
        storedDeliveryOptions("delivery", "REQUIRE");
        provisioner.provision(resource, props("""
                {"Name": "delivery", "DeliveryOptions": {"TlsPolicy": "OPTIONAL"}}
                """), deliveryOptionsUpdateContext("REQUIRE"));

        UpdateCleanupResult cleanup = provisioner.completeUpdate(resource);
        assertTrue(cleanup.applicable());
        assertTrue(cleanup.complete());
        provisioner.clearUpdate(resource);

        assertTrue(resource.getAttributes().keySet().stream().noneMatch(key -> key.endsWith("Snapshot")));
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(ses, times(1)).setConfigurationSetDeliveryOptions(any(), any(), any());
    }

    @Test
    void failedDeliveryOptionsUpdateLeavesNoSnapshot() throws Exception {
        StackResource resource = configurationSetResource("delivery");
        storedDeliveryOptions("delivery", "REQUIRE");
        doThrow(new AwsException("BadRequestException", "invalid", 400))
                .when(ses).setConfigurationSetDeliveryOptions(eq("delivery"), any(), eq("us-east-1"));
        JsonNode bogus = props("{\"Name\":\"delivery\",\"DeliveryOptions\":{\"TlsPolicy\":\"REQUIRED\"}}");
        ProvisionContext update = deliveryOptionsUpdateContext("REQUIRE");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource, bogus, update));

        assertTrue(failure.getMessage().startsWith("invalid (Service: SesV2, Status Code: 400, Request ID: "),
                failure.getMessage());
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        assertFalse(provisioner.completeUpdate(resource).applicable());
    }

    @Test
    void blankExplicitNameFailsBeforeCreation() throws Exception {
        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(
                configurationSetResource(null), props("{\"Name\":\"\"}"), context(null)));

        assertEquals("ValidationError", failure.getErrorCode());
        verify(ses, never()).createConfigurationSet(any(ConfigurationSet.class), any());
    }

    @Test
    void deletionToleratesOnlyMissingConfigurationSet() {
        doThrow(new AwsException("ConfigurationSetDoesNotExist", "gone", 400))
                .when(ses).deleteConfigurationSet("gone", "us-east-1");
        doThrow(new AwsException("InternalFailure", "failed", 500))
                .when(ses).deleteConfigurationSet("failed", "us-east-1");

        assertDoesNotThrow(() -> provisioner.delete("AWS::SES::ConfigurationSet", "gone", "us-east-1"));
        assertThrows(AwsException.class,
                () -> provisioner.delete("AWS::SES::ConfigurationSet", "failed", "us-east-1"));
    }

    @Test
    void createPassesTheTemplateTagsThroughTheValidatedCreate() throws Exception {
        StackResource resource = configurationSetResource(null);

        provisioner.provision(resource, props("""
                {"Name": "delivery", "Tags": [{"Key": "team", "Value": "mail"}, {"Key": "env", "Value": "dev"}]}
                """), context(null));

        ArgumentCaptor<ConfigurationSet> created = ArgumentCaptor.forClass(ConfigurationSet.class);
        verify(ses).createConfigurationSet(created.capture(), eq("us-east-1"));
        assertEquals(List.of(new Tag("team", "mail"), new Tag("env", "dev")), created.getValue().getTags());
        assertEquals("[\"team\",\"env\"]",
                resource.getAttributes().get(SesCfnProvisioner.CONFIGURATION_SET_TAG_KEYS_ATTR));
        verify(ses, never()).tagResource(any(), any(), any());
    }

    @Test
    void aTagKeyGivenTwiceTakesItsLastValue() throws Exception {
        provisioner.provision(configurationSetResource(null), props("""
                {"Name": "delivery", "Tags": [{"Key": "team", "Value": "a"}, {"Key": "team", "Value": "b"}]}
                """), context(null));

        verify(ses).createConfigurationSet(argThat(set -> List.of(new Tag("team", "b")).equals(set.getTags())),
                eq("us-east-1"));
    }

    @Test
    void tagsLeftOutByNoValueAreNotSet() throws Exception {
        provisioner.provision(configurationSetResource(null), props("""
                {"Name": "delivery", "Tags": [{"Key": "team", "Value": "mail"}, {"Ref": "AWS::NoValue"}]}
                """), ProvisionContexts.standalone(null, null));

        verify(ses).createConfigurationSet(argThat(set -> List.of(new Tag("team", "mail")).equals(set.getTags())),
                eq("us-east-1"));
    }

    @ParameterizedTest
    @ValueSource(strings = {"aws:reserved", "AWS:x", "Aws:x"})
    void aReservedTagKeyIsRefusedAsCloudFormationRefusesItBeforeCreation(String key) throws Exception {
        JsonNode properties = props("""
                {"Name": "delivery", "Tags": [{"Key": "%s", "Value": "x"}]}
                """.formatted(key));

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(configurationSetResource(null), properties, context(null)));

        assertEquals("aws: prefixed tag key names are not allowed for external use.", failure.getMessage());
        verify(ses, never()).createConfigurationSet(any(ConfigurationSet.class), any());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "[{\"Value\": \"x\"}]                                    | #/Tags/0: required key [Key] not found",
        "[{\"Key\": \"team\"}]                                   | #/Tags/0: required key [Value] not found",
        "[{\"Key\": \"team\", \"Value\": {\"Ref\": \"AWS::NoValue\"}}] | #/Tags/0: required key [Value] not found",
        "[{\"Key\": \"team\", \"Value\": \"x\", \"Extra\": \"y\"}]     | #: extraneous key [Extra] is not permitted",
        "\"team\"                                              | #/Tags: expected type: JSONArray, found: String",
        "{\"Key\": \"team\", \"Value\": \"mail\"}                  | #/Tags: expected type: JSONArray, found: JSONObject",
        "[\"team\"]                                            | #/Tags/0: expected type: JSONObject, found: String",
        "[{\"Key\": {\"Name\": \"team\"}, \"Value\": \"x\"}]         | #/Tags/0/Key: expected type: String, found: JSONObject"})
    void tagsOfAnotherShapeThanTheSchemaFailModelValidationBeforeCreation(String tags, String violation)
            throws Exception {
        JsonNode properties = props("{\"Name\": \"delivery\", \"Tags\": " + tags + "}");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(
                configurationSetResource(null), properties, ProvisionContexts.standalone(null, null)));

        assertEquals("InvalidRequest", failure.getErrorCode());
        assertEquals("Model validation failed (" + violation + ")", failure.getMessage());
        verify(ses, never()).createConfigurationSet(any(ConfigurationSet.class), any());
    }

    @ParameterizedTest
    @MethodSource("io.floci.aws.services.cloudformation.SesConfigurationSetViolations#severalViolations")
    void severalViolationsFailModelValidationAsTheHandlerReportsThem(String members, String message) throws Exception {
        JsonNode properties = props("{\"Name\": \"delivery\", " + SesConfigurationSetViolations.members(members) + "}");

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(
                configurationSetResource(null), properties, ProvisionContexts.standalone(null, null)));

        assertEquals("InvalidRequest", failure.getErrorCode());
        assertEquals(message, failure.getMessage());
        verify(ses, never()).createConfigurationSet(any(ConfigurationSet.class), any());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "{\"Name\": \"delivery\", \"DeliveryOptions\": {\"TlsPolicy\": \"OPTIONAL\"}, \"Tags\": [{\"Key\": \"team\", \"Value\": \"mail\"}, {\"Key\": \"env\", \"Value\": \"dev\"}]}",
        "{\"Name\": \"delivery\", \"Tags\": [{\"Key\": \"team\", \"Value\": \"mail\"}, {\"Key\": \"env\", \"Value\": \"prod\"}]}"})
    void inPlaceUpdateOfASetDeletedOutsideTheStackFailsAsTheHandlerFindsItGone(String updated) throws Exception {
        StackResource resource = taggedConfigurationSet();
        when(configurationSets.find("delivery", "us-east-1")).thenReturn(Optional.empty());
        JsonNode properties = props(updated);
        ProvisionContext update = taggedUpdateContext();

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource, properties, update));

        assertEquals("NotFound", failure.getErrorCode());
        assertEquals("Resource of type 'AWS::SES::ConfigurationSet' with identifier 'delivery' was not found.",
                failure.getMessage());
        verify(ses, never()).setConfigurationSetDeliveryOptions(any(), any(), any());
        verify(ses, never()).tagResource(any(), any(), any());
        verify(ses, never()).untagResource(any(), any(), any());
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        assertFalse(provisioner.completeUpdate(resource).applicable());
        assertTrue(provisioner.rollbackUpdate(resource));
        verify(ses, times(1)).createConfigurationSet(any(ConfigurationSet.class), any());
        verify(ses, never()).setConfigurationSetDeliveryOptions(any(), any(), any());
    }

    @ParameterizedTest
    @CsvSource(delimiter = '|', value = {
        "129 | 1  | #/Tags/0/Key: expected maxLength: 128, actual: 129",
        "4   | 51 | #/Tags: expected maximum item count: 50, found: 51"})
    void tagsTheSchemaRefusesFailModelValidationBeforeCreation(int keyLength, int count, String violation)
            throws Exception {
        StringBuilder tags = new StringBuilder();
        for (int i = 0; i < count; i++) {
            String key = (i + "k".repeat(keyLength)).substring(0, keyLength);
            tags.append(i == 0 ? "" : ",").append("{\"Key\": \"").append(key).append("\", \"Value\": \"v\"}");
        }
        JsonNode properties = props("{\"Name\": \"delivery\", \"Tags\": [" + tags + "]}");

        AwsException failure = assertThrows(AwsException.class,
                () -> provisioner.provision(configurationSetResource(null), properties, context(null)));

        assertEquals("InvalidRequest", failure.getErrorCode());
        assertEquals("Model validation failed (" + violation + ")", failure.getMessage());
        verify(ses, never()).createConfigurationSet(any(ConfigurationSet.class), any());
    }

    @Test
    void inPlaceUpdateTagsAndUntagsTheDifferenceWithoutCreatingAgain() throws Exception {
        StackResource resource = taggedConfigurationSet();

        provisioner.provision(resource, props("""
                {"Name": "delivery", "Tags": [{"Key": "env", "Value": "prod"}, {"Key": "owner", "Value": "ale"}]}
                """), taggedUpdateContext());

        verify(ses).untagResource(CONFIGURATION_SET_ARN, "us-east-1", List.of("team"));
        verify(ses).tagResource(CONFIGURATION_SET_ARN, "us-east-1",
                List.of(new Tag("env", "prod"), new Tag("owner", "ale")));
        verify(ses, times(1)).createConfigurationSet(any(ConfigurationSet.class), any());
        verify(ses, never()).setConfigurationSetDeliveryOptions(any(), any(), any());
        assertEquals("[\"env\",\"owner\"]",
                resource.getAttributes().get(SesCfnProvisioner.CONFIGURATION_SET_TAG_KEYS_ATTR));
    }

    @Test
    void updateWithoutTagsUntagsOnlyTheKeysTheStackWrote() throws Exception {
        StackResource resource = taggedConfigurationSet();
        ConfigurationSet set = new ConfigurationSet("delivery");
        set.setTags(List.of(new Tag("team", "mail"), new Tag("env", "dev"), new Tag("outside", "x")));
        stored(set);

        provisioner.provision(resource, props("{\"Name\": \"delivery\"}"), taggedUpdateContext());

        verify(ses).untagResource(CONFIGURATION_SET_ARN, "us-east-1", List.of("team", "env"));
        verify(ses, never()).tagResource(any(), any(), any());
        assertEquals("[]", resource.getAttributes().get(SesCfnProvisioner.CONFIGURATION_SET_TAG_KEYS_ATTR));
    }

    @Test
    void rollbackPutsBackTheTagsAnInPlaceUpdateChanged() throws Exception {
        StackResource resource = taggedConfigurationSet();
        provisioner.provision(resource, props("""
                {"Name": "delivery", "Tags": [{"Key": "env", "Value": "prod"}, {"Key": "owner", "Value": "ale"}]}
                """), taggedUpdateContext());

        assertTrue(provisioner.rollbackUpdate(resource));

        verify(ses).untagResource(CONFIGURATION_SET_ARN, "us-east-1", List.of("owner"));
        verify(ses).tagResource(CONFIGURATION_SET_ARN, "us-east-1",
                List.of(new Tag("team", "mail"), new Tag("env", "dev")));
        assertEquals("[\"team\",\"env\"]",
                resource.getAttributes().get(SesCfnProvisioner.CONFIGURATION_SET_TAG_KEYS_ATTR));
        assertFalse(provisioner.completeUpdate(resource).applicable());
    }

    @Test
    void failedTagUpdatePutsBackTheDeliveryOptionsAndTheTagsBeforeItPropagates() throws Exception {
        StackResource resource = taggedConfigurationSet();
        ConfigurationSet set = new ConfigurationSet("delivery");
        DeliveryOptions require = new DeliveryOptions();
        require.setTlsPolicy("REQUIRE");
        set.setDeliveryOptions(require);
        set.setTags(List.of(new Tag("team", "mail"), new Tag("env", "dev")));
        stored(set);
        doThrow(new AwsException("BadRequestException", "Tags can only contain letters", 400)).doNothing()
                .when(ses).tagResource(eq(CONFIGURATION_SET_ARN), eq("us-east-1"), any());
        JsonNode properties = props("""
                {"Name": "delivery", "DeliveryOptions": {"TlsPolicy": "OPTIONAL"},
                 "Tags": [{"Key": "team", "Value": "mail#"}]}
                """);
        ProvisionContext update = taggedUpdateContext();

        AwsException failure = assertThrows(AwsException.class, () -> provisioner.provision(resource, properties, update));

        assertTrue(failure.getMessage().startsWith("Tags can only contain letters (Service: SesV2, Status Code: 400, "),
                failure.getMessage());
        verify(ses).setConfigurationSetDeliveryOptions(eq("delivery"),
                argThat(options -> options != null && "OPTIONAL".equals(options.getTlsPolicy())), eq("us-east-1"));
        verify(ses).setConfigurationSetDeliveryOptions(eq("delivery"),
                argThat(options -> options != null && "REQUIRE".equals(options.getTlsPolicy())), eq("us-east-1"));
        verify(ses).tagResource(CONFIGURATION_SET_ARN, "us-east-1",
                List.of(new Tag("team", "mail"), new Tag("env", "dev")));
        assertFalse(provisioner.retainsFailedUpdateState(resource));
        assertFalse(provisioner.completeUpdate(resource).applicable());
    }

    /** A set a stack created with team=mail and env=dev, stored with those tags. */
    private StackResource taggedConfigurationSet() throws Exception {
        StackResource resource = configurationSetResource(null);
        provisioner.provision(resource, props(TAGGED_PROPERTIES), context(null));
        ConfigurationSet set = new ConfigurationSet("delivery");
        set.setTags(List.of(new Tag("team", "mail"), new Tag("env", "dev")));
        stored(set);
        return resource;
    }

    private ProvisionContext taggedUpdateContext() throws Exception {
        return configurationSetUpdateContext("delivery", props(TAGGED_PROPERTIES));
    }

    private void storedDeliveryOptions(String name, String tlsPolicy) {
        ConfigurationSet set = new ConfigurationSet(name);
        DeliveryOptions options = new DeliveryOptions();
        options.setTlsPolicy(tlsPolicy);
        set.setDeliveryOptions(options);
        stored(set);
    }

    /** SES holds {@code set} in us-east-1. */
    private void stored(ConfigurationSet set) {
        when(configurationSets.find(set.getName(), "us-east-1")).thenReturn(Optional.of(set));
    }

    private ProvisionContext deliveryOptionsUpdateContext(String priorTlsPolicy) throws Exception {
        String prior = priorTlsPolicy == null ? "{\"Name\":\"delivery\"}"
                : "{\"Name\":\"delivery\",\"DeliveryOptions\":{\"TlsPolicy\":\"" + priorTlsPolicy + "\"}}";
        return configurationSetUpdateContext("delivery", props(prior));
    }

    private Identity domain(String name) {
        Identity identity = new Identity(name, "Domain");
        identity.setDkimEnabled(true);
        identity.setDkimTokens(List.of("token1", "token2", "token3"));
        return identity;
    }

    private StackResource resource() {
        StackResource resource = new StackResource();
        resource.setLogicalId("Identity");
        resource.setResourceType("AWS::SES::EmailIdentity");
        resource.setAttributes(new HashMap<>());
        return resource;
    }

    private StackResource configurationSetResource(String physicalId) {
        StackResource resource = resource();
        resource.setLogicalId("ConfigurationSet");
        resource.setResourceType("AWS::SES::ConfigurationSet");
        resource.setPhysicalId(physicalId);
        return resource;
    }

    private ProvisionContext configurationSetUpdateContext(String priorPhysicalId, JsonNode priorProperties)
            throws Exception {
        return ProvisionContexts.update("us-east-1", "000000000000", "ses-stack",
                priorPhysicalId, priorProperties.toString());
    }

    private ProvisionContext context(String priorPhysicalId) {
        CloudFormationTemplateEngine engine = mock(CloudFormationTemplateEngine.class);
        when(engine.resolveNode(any())).thenAnswer(call -> call.getArgument(0));
        when(engine.resolveNodeOmittingNoValue(any())).thenAnswer(call -> call.getArgument(0));
        when(engine.omitNoValue(any())).thenAnswer(call -> call.getArgument(0));
        return new ProvisionContext(engine, "us-east-1", "000000000000", "ses-stack", priorPhysicalId);
    }

    private JsonNode props(String json) throws Exception {
        return mapper.readTree(json);
    }
}
