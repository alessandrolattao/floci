package io.floci.aws.services.cloudformation.provisioners;

import io.floci.aws.core.common.AwsException;

/**
 * Exceptions shared by extracted CloudFormation resource provisioners.
 */
public final class CfnExceptions {

    private CfnExceptions() {
    }

    /**
     * Thrown when an update requires replacing a custom-named resource that kept its name.
     */
    public static AwsException customNamedReplacement(String name) {
        return new AwsException("ValidationError",
                "CloudFormation cannot update a stack when a custom-named resource requires replacing. "
                        + "Rename " + name + " and update the stack again.", 400);
    }

    /**
     * Thrown as a resource handler fails when the resource of {@code type} with the physical id {@code id}
     * is gone, with its HandlerErrorCode NotFound.
     */
    public static AwsException notFound(String type, String id) {
        return new AwsException("NotFound", "Resource of type '" + type + "' with identifier '" + id
                + "' was not found.", 404);
    }
}
