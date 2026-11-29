package io.floci.aws.services.cloudformation.provisioners;

import com.fasterxml.jackson.databind.JsonNode;
import com.fasterxml.jackson.databind.ObjectMapper;
import com.fasterxml.jackson.databind.node.ObjectNode;
import io.floci.aws.core.common.AwsArnUtils;
import io.floci.aws.core.common.AwsException;
import io.floci.aws.services.cloudformation.CloudFormationTemplateEngine;
import io.floci.aws.services.cloudformation.model.StackResource;
import io.floci.aws.services.ses.SesConfigurationSetService;
import io.floci.aws.services.ses.SesIdentityService;
import io.floci.aws.services.ses.SesService;
import io.floci.aws.services.ses.SesV2Json;
import io.floci.aws.services.ses.model.ConfigurationSet;
import io.floci.aws.services.ses.model.DeliveryOptions;
import io.floci.aws.services.ses.model.Identity;
import io.floci.aws.services.ses.model.Tag;
import jakarta.enterprise.context.ApplicationScoped;
import jakarta.inject.Inject;

import java.util.ArrayList;
import java.util.Collection;
import java.util.HashMap;
import java.util.HashSet;
import java.util.Iterator;
import java.util.LinkedHashMap;
import java.util.List;
import java.util.Map;
import java.util.Set;

@ApplicationScoped
public class SesCfnProvisioner implements CfnResourceProvisioner {

    private static final String TYPE = "AWS::SES::EmailIdentity";
    private static final String CONFIGURATION_SET_TYPE = "AWS::SES::ConfigurationSet";
    private static final String DEFAULT_KEY_LENGTH = "RSA_2048_BIT";
    private static final String MANAGED_TAGS_ATTR = "__FlociSesManagedTags";
    private static final String UPDATE_SNAPSHOT_ATTR = "__FlociSesUpdateSnapshot";
    private static final String CONFIGURATION_SET_SNAPSHOT_ATTR = "__FlociSesConfigurationSetUpdateSnapshot";
    static final String CONFIGURATION_SET_TAG_KEYS_ATTR = "__FlociSesConfigurationSetTagKeys";
    private static final String DELIVERY_OPTIONS = "DeliveryOptions";
    private static final String MAX_DELIVERY_SECONDS = "MaxDeliverySeconds";
    private static final String TAGS = "Tags";
    private static final String RESERVED_TAG_KEY_PREFIX = "aws:";
    private static final ObjectMapper MAPPER = new ObjectMapper().findAndRegisterModules();
    private final SesService sesService;
    private final SesIdentityService identityService;
    private final SesConfigurationSetService configurationSets;

    @Inject
    public SesCfnProvisioner(SesService sesService, SesIdentityService identityService,
                             SesConfigurationSetService configurationSets) {
        this.sesService = sesService;
        this.identityService = identityService;
        this.configurationSets = configurationSets;
    }

    @Override
    public Set<String> resourceTypes() {
        return Set.of(TYPE, CONFIGURATION_SET_TYPE);
    }

    @Override
    public void provision(StackResource resource, JsonNode props, ProvisionContext ctx) {
        switch (resource.getResourceType()) {
            case CONFIGURATION_SET_TYPE -> provisionConfigurationSet(resource, props, ctx);
            case TYPE -> provisionIdentity(resource, props, ctx);
            default -> throw invalid("Unsupported SES resource type " + resource.getResourceType() + ".");
        }
    }

    private void provisionIdentity(StackResource resource, JsonNode props, ProvisionContext ctx) {
        Properties desired = readProperties(props, ctx);
        boolean recoveredSnapshot = false;
        if (resource.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR)) {
            // A previous rollback may have failed to persist the last successful identity. Restore
            // it before either an in-place update or replacement can overwrite its snapshot.
            rollbackUpdate(resource);
            recoveredSnapshot = true;
            ctx = ctx.withPriorPhysicalId(resource.getPhysicalId());
        }
        String identityName = desired.identity();
        boolean updating = ctx.reusesPriorEntity(identityName);
        Map<String, String> attributesBefore = new HashMap<>(resource.getAttributes());
        boolean created = false;
        try {
            Identity identity;
            if (updating) {
                identity = identityService.getIdentityVerificationAttributes(identityName, ctx.region());
                if (identity == null) {
                    throw new AwsException("NotFoundException", "Email identity " + identityName
                            + " does not exist.", 404);
                }
                snapshotUpdate(resource, identity, ctx);
            } else {
                identity = sesService.createEmailIdentity(identityName, desired.configurationSet(),
                        desired.tags(), ctx.region());
                created = true;
            }
            reconcile(resource, identity, desired, ctx);
            Identity current = identityService.getIdentityVerificationAttributes(identityName, ctx.region());
            if (current == null) {
                throw new AwsException("NotFoundException", "Email identity " + identityName + " does not exist.", 404);
            }
            resource.setPhysicalId(identityName);
            populateDkimAttributes(resource, current);
            resource.getAttributes().put(MANAGED_TAGS_ATTR, MAPPER.valueToTree(desired.tags()).toString());
            ReplacementCleanup.record(resource, ctx, attributesBefore);
            if (ctx.isUpdate() && !updating) {
                ObjectNode snapshot = MAPPER.createObjectNode();
                snapshot.put("managedTags", attributesBefore.get(MANAGED_TAGS_ATTR));
                resource.getAttributes().put(UPDATE_SNAPSHOT_ATTR, snapshot.toString());
            }
        } catch (RuntimeException failure) {
            if (!updating && created) {
                try {
                    sesService.deleteIdentity(identityName, ctx.region());
                    resource.setPhysicalId(ctx.priorPhysicalId());
                    resource.getAttributes().clear();
                    resource.getAttributes().putAll(attributesBefore);
                } catch (RuntimeException cleanupFailure) {
                    if (!ctx.isUpdate()) {
                        resource.setPhysicalId(identityName);
                        resource.getAttributes().put(CfnRollback.ROLLBACK_OWNED_ATTR, "true");
                    }
                    ReplacementCleanup.recordOrphan(resource, identityName, TYPE, ctx.region());
                    failure.addSuppressed(cleanupFailure);
                }
            }
            if (recoveredSnapshot && !resource.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR)) {
                // The prior recovery already restored the live identity. Keep the attempted
                // resource so the rollback walker does not put the stale snapshot back over it.
                resource.getAttributes().put(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR, "true");
            }
            throw failure;
        }
    }

    @Override
    public void delete(String resourceType, String physicalId, String region) {
        if (CONFIGURATION_SET_TYPE.equals(resourceType)) {
            CfnDeletes.safeDelete("SES configuration set", physicalId,
                    () -> sesService.deleteConfigurationSet(physicalId, region), "ConfigurationSetDoesNotExist");
        } else {
            sesService.deleteIdentity(physicalId, region);
        }
    }

    private void provisionConfigurationSet(StackResource resource, JsonNode props, ProvisionContext ctx) {
        JsonNode resolved = props == null ? null : ctx.engine().resolveNodeOmittingNoValue(props);
        if (resolved != null && !resolved.isObject()) {
            throw invalid("Properties must be an object.");
        }
        if (resolved != null) {
            validateKeys(resolved, Set.of("Name", DELIVERY_OPTIONS, TAGS), "Properties");
        }
        String explicitName = optionalText(resolved, "Name");
        if (explicitName != null && explicitName.isBlank()) {
            throw invalid("Name must not be empty.");
        }
        CfnPropertyTypes.Reader types = new CfnPropertyTypes.Reader(ctx.engine()).checkingSchemaKeywords();
        // DeliveryOptions before Tags, the order the handler reports their violations in.
        JsonNode readDeliveryOptions = types.readProperty(CONFIGURATION_SET_TYPE, resolved, DELIVERY_OPTIONS);
        JsonNode readTags = types.readProperty(CONFIGURATION_SET_TYPE, resolved, TAGS);
        refuseReservedTagKeys(readTags);
        types.finish();
        JsonNode declaredDeliveryOptions = deliveryOptions(readDeliveryOptions);
        Map<String, String> tags = configurationSetTags(readTags);
        DeliveryOptions deliveryOptions = declaredDeliveryOptions == null
                ? null : SesV2Json.parseDeliveryOptions(declaredDeliveryOptions);
        boolean declaredReplacement = ctx.isUpdate()
                && ctx.changes(CONFIGURATION_SET_TYPE, props).requiresReplacement();
        String name = declaredReplacement && explicitName == null
                ? ctx.generatePhysicalName(resource.getLogicalId(), 64, false)
                : ctx.stablePhysicalName(explicitName, resource.getLogicalId(), 64, false);
        boolean replacing = ctx.isUpdate()
                && (declaredReplacement || !name.equals(ctx.priorPhysicalId()));
        if (replacing && name.equals(ctx.priorPhysicalId())) {
            throw CfnExceptions.customNamedReplacement(name);
        }

        Map<String, String> attributesBefore = new HashMap<>(resource.getAttributes());
        boolean priorStub = ctx.isUpdate()
                && CfnResourceDispatcher.isStub(ctx.priorPhysicalId(), attributesBefore);
        boolean created = !ctx.reusesPriorEntity(name) || priorStub;
        if (created) {
            ConfigurationSet configurationSet = new ConfigurationSet(name);
            configurationSet.setDeliveryOptions(deliveryOptions);
            configurationSet.setTags(tagList(tags));
            try {
                sesService.createConfigurationSet(configurationSet, ctx.region());
            } catch (AwsException refusal) {
                throw sesRefusal(refusal);
            }
        } else {
            boolean setsDeliveryOptions = declaredDeliveryOptions != null
                    || ctx.droppedProperties(resolved).contains(DELIVERY_OPTIONS);
            updateConfigurationSetInPlace(resource, ctx, name, setsDeliveryOptions, deliveryOptions, tags);
        }
        Ec2Tags.recordKeys(resource, CONFIGURATION_SET_TAG_KEYS_ATTR, tags);
        resource.setPhysicalId(name);
        ReplacementCleanup.record(resource, ctx, attributesBefore, replacing);
    }

    /**
     * An in-place update: the delivery options, when this template declares them or drops the ones
     * the previous template declared, then the tags the stack owns, driven to the template while a
     * tag added outside the stack stays. What they were is recorded first, so a later resource's
     * failure rolls them back, and a failure of the tags puts both back before it propagates
     * (measured in eu-west-1, 2026-11-29: every failed update leaves the set's tags as they were). A
     * set deleted outside the stack fails the update as the handler finds it gone, whatever the update
     * changes, and its rollback leaves it gone (measured in eu-west-1, 2026-11-29).
     */
    private void updateConfigurationSetInPlace(StackResource resource, ProvisionContext ctx, String name,
                                               boolean setsDeliveryOptions, DeliveryOptions deliveryOptions,
                                               Map<String, String> tags) {
        Set<String> owned = Ec2Tags.ownedKeys(resource, CONFIGURATION_SET_TAG_KEYS_ATTR, ctx);
        Set<String> touched = Ec2Tags.touched(owned, tags);
        if (!setsDeliveryOptions && touched.isEmpty()) {
            return;
        }
        ConfigurationSet current = configurationSets.find(name, ctx.region())
                .orElseThrow(() -> CfnExceptions.notFound(CONFIGURATION_SET_TYPE, name));
        String arn = sesArn("configuration-set/" + name, ctx);
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.put("region", ctx.region());
        snapshot.put("arn", arn);
        if (setsDeliveryOptions) {
            snapshot.set(DELIVERY_OPTIONS, MAPPER.valueToTree(current.getDeliveryOptions()));
            try {
                sesService.setConfigurationSetDeliveryOptions(name, deliveryOptions, ctx.region());
            } catch (AwsException refusal) {
                throw sesRefusal(refusal);
            }
        }
        Ec2Tags.snapshotOwned(snapshot, owned, tags, tagMap(current.getTags()),
                resource.getAttributes().get(CONFIGURATION_SET_TAG_KEYS_ATTR));
        resource.getAttributes().put(CONFIGURATION_SET_SNAPSHOT_ATTR, snapshot.toString());
        CfnRollback.guarded(resource, ctx, false, () -> { }, () -> restoreConfigurationSet(resource), () -> {
            try {
                reconcileConfigurationSetTags(arn, ctx.region(), touched, tags);
            } catch (AwsException refusal) {
                throw sesRefusal(refusal);
            }
        });
    }

    private void reconcileConfigurationSetTags(String arn, String region, Collection<String> managedKeys,
                                               Map<String, String> desired) {
        CfnRollback.reconcileTags(managedKeys, desired, dropped -> sesService.untagResource(arn, region, dropped),
                added -> sesService.tagResource(arn, region, tagList(added)));
    }

    /**
     * A template tag key starting with {@code aws:}, in any case, is refused by CloudFormation itself,
     * before the resource handler runs, with no handler wrapper (measured in eu-west-1, 2026-11-29:
     * aws:reserved, AWS:x and Aws:x).
     */
    private void refuseReservedTagKeys(JsonNode tags) {
        if (tags == null) {
            return;
        }
        for (JsonNode tag : tags) {
            JsonNode key = tag.get("Key");
            if (key != null && key.isTextual() && key.textValue().regionMatches(true, 0, RESERVED_TAG_KEY_PREFIX, 0,
                    RESERVED_TAG_KEY_PREFIX.length())) {
                throw invalid("aws: prefixed tag key names are not allowed for external use.");
            }
        }
    }

    /**
     * The template's {@code Tags}, as {@code CfnPropertyTypes.Reader} read them, each with its text
     * {@code Key} and {@code Value}, by key, as the resource handler hands them to SES: a key given
     * twice takes its last value (measured in eu-west-1, 2026-11-29: Key team as a, then as b, gives
     * team=b).
     */
    private Map<String, String> configurationSetTags(JsonNode read) {
        Map<String, String> tags = new LinkedHashMap<>();
        if (read == null) {
            return tags;
        }
        for (JsonNode tag : read) {
            tags.put(tag.get("Key").textValue(), tag.get("Value").textValue());
        }
        return tags;
    }

    private static List<Tag> tagList(Map<String, String> tags) {
        return tags.entrySet().stream().map(tag -> new Tag(tag.getKey(), tag.getValue())).toList();
    }

    private static Map<String, String> tagMap(List<Tag> tags) {
        Map<String, String> map = new LinkedHashMap<>();
        tags.forEach(tag -> map.put(tag.key(), tag.value()));
        return map;
    }

    /**
     * The template's {@code DeliveryOptions}, as {@code CfnPropertyTypes.Reader} read them against the
     * resource schema with number text converted and checked as CloudFormation does, as the resource
     * handler hands them to SES: a {@code MaxDeliverySeconds} with a fraction cut to its whole seconds
     * (measured in eu-west-1, 2026-11-29: 450.5 and "450.5" are set as 450).
     */
    private ObjectNode deliveryOptions(JsonNode read) {
        if (!(read instanceof ObjectNode options)) {
            return null;
        }
        JsonNode seconds = options.get(MAX_DELIVERY_SECONDS);
        if (seconds != null && seconds.isNumber()) {
            options.put(MAX_DELIVERY_SECONDS, seconds.decimalValue().longValue());
        }
        return options;
    }

    /** A SES refusal as the resource handler reports it: SES's message and the SDK's description of the call. */
    private static AwsException sesRefusal(AwsException refusal) {
        return new AwsException(refusal.getErrorCode(), CloudFormationTemplateEngine.sdkV2ErrorMessage(
                refusal.getMessage(), "SesV2", refusal.getHttpStatus()), refusal.getHttpStatus());
    }

    /** Puts back the delivery options and the tags an in-place update changed, as they were before it. */
    private void restoreConfigurationSet(StackResource resource) {
        JsonNode snapshot = CfnRollback.updateSnapshot(resource, CONFIGURATION_SET_SNAPSHOT_ATTR);
        if (snapshot == null) {
            return;
        }
        String region = CfnRollback.snapshotText(snapshot, "region");
        if (snapshot.has(DELIVERY_OPTIONS)) {
            JsonNode stored = snapshot.get(DELIVERY_OPTIONS);
            DeliveryOptions previous = stored.isObject() ? MAPPER.convertValue(stored, DeliveryOptions.class) : null;
            sesService.setConfigurationSetDeliveryOptions(resource.getPhysicalId(), previous, region);
        }
        List<String> touched = new ArrayList<>();
        snapshot.path("touched").forEach(key -> touched.add(key.asText()));
        reconcileConfigurationSetTags(CfnRollback.snapshotText(snapshot, "arn"), region, touched,
                CfnRollback.snapshotTags(snapshot));
        Ec2Tags.restoreRecord(resource, CONFIGURATION_SET_TAG_KEYS_ATTR, snapshot);
        resource.getAttributes().remove(CONFIGURATION_SET_SNAPSHOT_ATTR);
    }

    @Override
    public void delete(StackResource resource, String region) {
        UpdateCleanupResult cleanup = ReplacementCleanup.complete(resource, this::delete);
        if (cleanup.applicable() && !cleanup.complete()) {
            throw new AwsException("InternalFailure",
                    "Could not delete displaced SES resource " + cleanup.previousPhysicalId()
                            + ": " + cleanup.failureReason(), 500);
        }
        delete(resource.getResourceType(), resource.getPhysicalId(), region);
        resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public boolean hasReplacementUpdate(StackResource resource) {
        return ReplacementCleanup.hasReplacement(resource);
    }

    @Override
    public String updateCleanupPhysicalId(StackResource resource) {
        return ReplacementCleanup.cleanupPhysicalId(resource);
    }

    @Override
    public UpdateCleanupResult completeUpdate(StackResource resource) {
        if ("UPDATE_FAILED".equals(resource.getStatus())
                && resource.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR)) {
            throw new AwsException("InternalFailure",
                    "SES identity rollback is still pending for " + resource.getPhysicalId(), 500);
        }
        UpdateCleanupResult cleanup = ReplacementCleanup.complete(resource, this::delete);
        if (!cleanup.applicable() && (resource.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR)
                || resource.getAttributes().containsKey(CONFIGURATION_SET_SNAPSHOT_ATTR))) {
            return new UpdateCleanupResult(true, true, null, 0, null);
        }
        return cleanup;
    }

    @Override
    public UpdateCleanupResult completeDeleteCleanup(StackResource resource) {
        return ReplacementCleanup.complete(resource, this::delete);
    }

    @Override
    public void clearDeleteCleanup(StackResource resource) {
        ReplacementCleanup.clear(resource);
    }

    @Override
    public void clearUpdate(StackResource resource) {
        ReplacementCleanup.clear(resource);
        resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
        resource.getAttributes().remove(CONFIGURATION_SET_SNAPSHOT_ATTR);
    }

    @Override
    public boolean retainsFailedUpdateState(StackResource resource) {
        // Orphan cleanup is additive ownership, not a mutation of the prior identity. A completed
        // recovery also keeps the attempted resource when a replacement then fails, so the engine
        // must not restore the stale snapshot from the previous resource object.
        return resource.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR)
                || resource.getAttributes().containsKey(CfnRollback.UPDATE_ROLLBACK_RESTORED_ATTR);
    }

    @Override
    public boolean requiresUpdateRecovery(StackResource resource) {
        return "UPDATE_FAILED".equals(resource.getStatus())
                && resource.getAttributes().containsKey(UPDATE_SNAPSHOT_ATTR);
    }

    @Override
    public boolean rollbackUpdate(StackResource resource) {
        if (CONFIGURATION_SET_TYPE.equals(resource.getResourceType())) {
            if (!ReplacementCleanup.rollback(resource, this::delete)) {
                restoreConfigurationSet(resource);
            }
            return true;
        }
        if (ReplacementCleanup.rollback(resource, this::delete)) {
            restoreManagedTags(resource, readSnapshot(resource));
            resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
            return true;
        }
        JsonNode snapshot = readSnapshot(resource);
        if (snapshot == null) {
            return false;
        }
        if (!snapshot.has("identity")) {
            restoreManagedTags(resource, snapshot);
            resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
            return true;
        }
        String region = snapshot.path("region").asText();
        try {
            Identity previous = MAPPER.treeToValue(snapshot.path("identity"), Identity.class);
            identityService.save(previous, region);
            populateDkimAttributes(resource, previous);
        } catch (Exception failure) {
            throw new IllegalStateException("Could not restore SES identity update snapshot", failure);
        }
        restoreManagedTags(resource, snapshot);
        resource.getAttributes().remove(UPDATE_SNAPSHOT_ATTR);
        return true;
    }

    private void restoreManagedTags(StackResource resource, JsonNode snapshot) {
        JsonNode managedTags = snapshot == null ? null : snapshot.path("managedTags");
        if (managedTags != null && managedTags.isTextual()) {
            resource.getAttributes().put(MANAGED_TAGS_ATTR, managedTags.textValue());
        } else {
            resource.getAttributes().remove(MANAGED_TAGS_ATTR);
        }
    }

    private void snapshotUpdate(StackResource resource, Identity identity, ProvisionContext ctx) {
        ObjectNode snapshot = MAPPER.createObjectNode();
        snapshot.set("identity", MAPPER.valueToTree(identity));
        snapshot.put("region", ctx.region());
        snapshot.put("managedTags", resource.getAttributes().get(MANAGED_TAGS_ATTR));
        resource.getAttributes().put(UPDATE_SNAPSHOT_ATTR, snapshot.toString());
    }

    private JsonNode readSnapshot(StackResource resource) {
        String raw = resource.getAttributes().get(UPDATE_SNAPSHOT_ATTR);
        if (raw == null) {
            return null;
        }
        try {
            return MAPPER.readTree(raw);
        } catch (Exception failure) {
            throw new IllegalStateException("Invalid SES identity update snapshot", failure);
        }
    }

    private void reconcile(StackResource resource, Identity current, Properties desired, ProvisionContext ctx) {
        String identityName = desired.identity();
        String region = ctx.region();
        if (!same(current.getConfigurationSetName(), desired.configurationSet())) {
            sesService.setEmailIdentityConfigurationSet(identityName, desired.configurationSet(), region);
        }

        if ("Domain".equals(current.getIdentityType())) {
            String keyLength = desired.nextSigningKeyLength() == null
                    ? DEFAULT_KEY_LENGTH : desired.nextSigningKeyLength();
            if (!keyLength.equals(current.getDkimNextSigningKeyLength())) {
                identityService.putDkimSigningAttributes(identityName, "AWS_SES", null, keyLength, region);
            }
        }

        boolean signingEnabled = desired.signingEnabled() != null
                ? desired.signingEnabled() : "Domain".equals(current.getIdentityType());
        if (current.isDkimEnabled() != signingEnabled) {
            identityService.setDkimAttributes(identityName, signingEnabled, region);
        }

        String mailFromDomain = desired.mailFromDomain();
        String currentMailFromDomain = current.getMailFromDomain();
        String behavior = desired.behaviorOnMxFailure() == null
                ? "UseDefaultValue" : desired.behaviorOnMxFailure();
        if (!same(currentMailFromDomain, mailFromDomain)
                || (mailFromDomain != null && !behavior.equals(current.getBehaviorOnMxFailure()))) {
            identityService.setMailFromDomain(identityName,
                    mailFromDomain == null ? "" : mailFromDomain, behavior, region);
        }

        boolean forwarding = desired.emailForwardingEnabled() == null || desired.emailForwardingEnabled();
        if (current.isFeedbackForwardingEnabled() != forwarding) {
            identityService.setFeedbackForwardingEnabled(identityName, forwarding, region);
        }

        reconcileTags(resource, identityName, desired.tags(), ctx);
    }

    private void reconcileTags(StackResource resource, String identityName, List<Tag> desired, ProvisionContext ctx) {
        String arn = sesArn("identity/" + identityName, ctx);
        List<Tag> current = sesService.listResourceTags(arn, ctx.region());
        List<Tag> previouslyManaged = managedTags(resource, ctx.reusesPriorEntity(identityName), current);
        Map<String, String> desiredByKey = new HashMap<>();
        for (Tag tag : desired) {
            desiredByKey.put(tag.key(), tag.value());
        }
        List<String> staleKeys = new ArrayList<>();
        Map<String, String> currentByKey = new HashMap<>();
        for (Tag tag : current) {
            currentByKey.put(tag.key(), tag.value());
        }
        for (Tag tag : previouslyManaged) {
            if (!desiredByKey.containsKey(tag.key()) && currentByKey.containsKey(tag.key())) {
                staleKeys.add(tag.key());
            }
        }
        if (!staleKeys.isEmpty()) {
            sesService.untagResource(arn, ctx.region(), staleKeys);
        }
        List<Tag> changed = new ArrayList<>();
        for (Tag tag : desired) {
            if (!tag.value().equals(currentByKey.get(tag.key()))) {
                changed.add(tag);
            }
        }
        if (!changed.isEmpty()) {
            sesService.tagResource(arn, ctx.region(), changed);
        }
    }

    private List<Tag> managedTags(StackResource resource, boolean updating, List<Tag> current) {
        if (!updating) {
            return current;
        }
        String raw = resource.getAttributes().get(MANAGED_TAGS_ATTR);
        if (raw == null) {
            return List.of();
        }
        try {
            JsonNode stored = MAPPER.readTree(raw);
            List<Tag> tags = new ArrayList<>();
            for (JsonNode tag : stored) {
                tags.add(new Tag(tag.path("Key").asText(), tag.path("Value").asText()));
            }
            return tags;
        } catch (Exception failure) {
            throw new IllegalStateException("Invalid SES identity managed tags", failure);
        }
    }

    /** The ARN of the SES {@code resource} (its type, a slash and its name) in the stack's Region and account. */
    private static String sesArn(String resource, ProvisionContext ctx) {
        return AwsArnUtils.Arn.of("ses", ctx.region(), ctx.accountId(), resource).toString();
    }

    private void populateDkimAttributes(StackResource resource, Identity identity) {
        List<String> tokens = identity != null && "Domain".equals(identity.getIdentityType())
                && "AWS_SES".equals(identity.getDkimSigningAttributesOrigin())
                && identity.getDkimTokens() != null ? identity.getDkimTokens() : List.of();
        String[] names = new String[3];
        String[] values = new String[3];
        for (int index = 0; index < 3; index++) {
            String token = index < tokens.size() ? tokens.get(index) : null;
            names[index] = token == null ? "" : token + "._domainkey." + identity.getIdentity();
            values[index] = token == null ? "" : token + "." + SesIdentityService.DKIM_SIGNING_HOSTED_ZONE;
        }
        resource.getAttributes().put("DkimDNSTokenName1", names[0]);
        resource.getAttributes().put("DkimDNSTokenName2", names[1]);
        resource.getAttributes().put("DkimDNSTokenName3", names[2]);
        resource.getAttributes().put("DkimDNSTokenValue1", values[0]);
        resource.getAttributes().put("DkimDNSTokenValue2", values[1]);
        resource.getAttributes().put("DkimDNSTokenValue3", values[2]);
    }

    private Properties readProperties(JsonNode props, ProvisionContext ctx) {
        if (props == null || !props.isObject()) {
            throw invalid("EmailIdentity is required.");
        }
        validateKeys(props, Set.of("EmailIdentity", "ConfigurationSetAttributes", "DkimSigningAttributes",
                "DkimAttributes", "MailFromAttributes", "FeedbackAttributes", "Tags"), "Properties");
        String identity = requiredText(ctx.engine().resolveNode(props.get("EmailIdentity")), "EmailIdentity");
        JsonNode config = object(props, "ConfigurationSetAttributes", Set.of("ConfigurationSetName"), ctx);
        String configurationSet = optionalText(config, "ConfigurationSetName");
        if (configurationSet != null && configurationSet.isEmpty()) {
            configurationSet = null;
        }

        JsonNode signing = object(props, "DkimSigningAttributes",
                Set.of("DomainSigningSelector", "DomainSigningPrivateKey", "NextSigningKeyLength"), ctx);
        if (optionalText(signing, "DomainSigningSelector") != null
                || optionalText(signing, "DomainSigningPrivateKey") != null) {
            throw invalid("BYODKIM is not supported by this CloudFormation resource.");
        }
        String keyLength = optionalText(signing, "NextSigningKeyLength");
        if (keyLength != null && !Set.of("RSA_1024_BIT", DEFAULT_KEY_LENGTH).contains(keyLength)) {
            throw invalid("NextSigningKeyLength must be RSA_1024_BIT or RSA_2048_BIT.");
        }
        if (identity.contains("@") && keyLength != null) {
            throw invalid("DkimSigningAttributes requires a domain identity.");
        }

        JsonNode dkim = object(props, "DkimAttributes", Set.of("SigningEnabled"), ctx);
        Boolean signingEnabled = optionalBoolean(dkim, "SigningEnabled");
        JsonNode mailFrom = object(props, "MailFromAttributes",
                Set.of("MailFromDomain", "BehaviorOnMxFailure"), ctx);
        String mailFromDomain = optionalText(mailFrom, "MailFromDomain");
        if (mailFromDomain != null && mailFromDomain.isEmpty()) {
            mailFromDomain = null;
        }
        String behavior = optionalText(mailFrom, "BehaviorOnMxFailure");
        if (behavior != null) {
            behavior = switch (behavior) {
                case "USE_DEFAULT_VALUE" -> "UseDefaultValue";
                case "REJECT_MESSAGE" -> "RejectMessage";
                default -> throw invalid("BehaviorOnMxFailure must be USE_DEFAULT_VALUE or REJECT_MESSAGE.");
            };
            if (mailFromDomain == null) {
                throw invalid("MailFromDomain is required when BehaviorOnMxFailure is set.");
            }
        }
        JsonNode feedback = object(props, "FeedbackAttributes", Set.of("EmailForwardingEnabled"), ctx);
        Boolean forwarding = optionalBoolean(feedback, "EmailForwardingEnabled");
        return new Properties(identity, configurationSet, keyLength, signingEnabled, mailFromDomain,
                behavior, forwarding, readTags(props, ctx));
    }

    private List<Tag> readTags(JsonNode props, ProvisionContext ctx) {
        if (!props.has("Tags")) {
            return List.of();
        }
        JsonNode tags = ctx.engine().resolveNodeOmittingNoValue(props.get("Tags"));
        if (tags == null || tags.isNull() || tags.isMissingNode()) {
            return List.of();
        }
        if (!tags.isArray()) {
            throw invalid("Tags must be an array.");
        }
        List<Tag> parsed = new ArrayList<>();
        Set<String> keys = new HashSet<>();
        for (JsonNode tag : tags) {
            if (!tag.isObject()) {
                throw invalid("Each tag must be an object.");
            }
            validateKeys(tag, Set.of("Key", "Value"), "Tag");
            String key = requiredText(tag.get("Key"), "Tag.Key");
            String value = text(tag.get("Value"), "Tag.Value");
            if (!keys.add(key)) {
                throw invalid("Duplicate tag key: " + key);
            }
            parsed.add(new Tag(key, value));
        }
        return parsed;
    }

    private JsonNode object(JsonNode props, String name, Set<String> allowed, ProvisionContext ctx) {
        if (props == null || !props.has(name)) {
            return null;
        }
        JsonNode resolved = ctx.engine().resolveNodeOmittingNoValue(props.get(name));
        if (resolved == null || resolved.isNull() || resolved.isMissingNode()) {
            return null;
        }
        if (!resolved.isObject()) {
            throw invalid(name + " must be an object.");
        }
        validateKeys(resolved, allowed, name);
        return resolved;
    }

    private void validateKeys(JsonNode object, Set<String> allowed, String name) {
        Iterator<String> fields = object.fieldNames();
        while (fields.hasNext()) {
            String field = fields.next();
            if (!allowed.contains(field)) {
                throw invalid(name + " has unsupported property " + field + ".");
            }
        }
    }

    private String optionalText(JsonNode props, String name) {
        return props == null || !props.has(name) || props.get(name).isNull()
                ? null : text(props.get(name), name);
    }

    private String requiredText(JsonNode node, String name) {
        String value = text(node, name);
        if (value.isBlank()) {
            throw invalid(name + " must not be empty.");
        }
        return value;
    }

    private String text(JsonNode node, String name) {
        if (node == null || !node.isTextual()) {
            throw invalid(name + " must be a string.");
        }
        return node.textValue();
    }

    private Boolean optionalBoolean(JsonNode props, String name) {
        if (props == null || !props.has(name) || props.get(name).isNull()) {
            return null;
        }
        JsonNode node = props.get(name);
        if (!node.isBoolean()) {
            throw invalid(name + " must be a boolean.");
        }
        return node.booleanValue();
    }

    private boolean same(String left, String right) {
        return left == null ? right == null : left.equals(right);
    }

    private AwsException invalid(String message) {
        return new AwsException("ValidationError", message, 400);
    }

    private record Properties(String identity, String configurationSet, String nextSigningKeyLength,
                              Boolean signingEnabled, String mailFromDomain, String behaviorOnMxFailure,
                              Boolean emailForwardingEnabled, List<Tag> tags) {}
}
