package com.prodigalgal.remotecontrolmcp.center;

import org.springframework.aot.hint.RuntimeHints;
import org.springframework.aot.hint.RuntimeHintsRegistrar;
import org.springframework.aot.hint.MemberCategory;

/** Keeps the Liquibase changelog available to the direct Native migration path. */
public final class RemoteControlCenterRuntimeHints implements RuntimeHintsRegistrar {
    @Override
    public void registerHints(RuntimeHints hints, ClassLoader classLoader) {
        hints.resources().registerPattern("db/changelog/.*");
        // Jackson 3 introspects record components through Class#getRecordComponents
        // at runtime. Native Image needs the accessors/constructors declared
        // explicitly; otherwise /api/v1/admin/releases fails while serializing
        // the catalog even though the GitHub fetch itself succeeded.
        var recordMembers = new MemberCategory[]{
                MemberCategory.INVOKE_PUBLIC_METHODS,
                MemberCategory.INVOKE_DECLARED_CONSTRUCTORS};
        hints.reflection().registerType(ReleaseCatalogService.CatalogView.class, recordMembers);
        hints.reflection().registerType(ReleaseCatalogService.ReleaseView.class, recordMembers);
        hints.reflection().registerType(ReleaseCatalogService.ReleaseAssetView.class, recordMembers);
        hints.reflection().registerType(ReleaseManifestService.class, recordMembers);
        hints.reflection().registerType(ReleaseManifestService.ManifestWire.class, recordMembers);
        hints.reflection().registerType(AdminController.ConfigureGeminiOAuthRequest.class, recordMembers);
        hints.reflection().registerType(AdminController.CreateOAuthClientRequest.class, recordMembers);
        hints.reflection().registerType(AdminController.UpdateOAuthClientRequest.class, recordMembers);
        hints.reflection().registerType(AdminController.UpdateOAuthSettingsRequest.class, recordMembers);
        hints.reflection().registerType(AdminController.UpdateMachineMetadataRequest.class, recordMembers);
        hints.reflection().registerType(McpOAuthController.DcrRequest.class, recordMembers);
        // MCP's JSON error mapper inspects Throwable#getCause when a client
        // sends a malformed session/request.  Register the base Throwable
        // methods so Native Image returns a real JSON-RPC error instead of a
        // secondary MissingReflectionRegistrationError/HTTP 500.
        hints.reflection().registerType(Throwable.class, MemberCategory.INVOKE_PUBLIC_METHODS);
        // Jackson also serializes each stack frame in that error payload.
        // Keep StackTraceElement accessors reachable for Native Image so an
        // error response cannot fail while rendering its diagnostic frames.
        hints.reflection().registerType(StackTraceElement.class, MemberCategory.INVOKE_PUBLIC_METHODS);
    }
}
