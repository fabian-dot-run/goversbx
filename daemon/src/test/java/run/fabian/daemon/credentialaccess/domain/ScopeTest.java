package run.fabian.daemon.credentialaccess.domain;

import org.junit.jupiter.api.Test;

import java.util.List;
import java.util.Map;
import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertFalse;
import static org.junit.jupiter.api.Assertions.assertTrue;

/** S1. */
class ScopeTest {

    private static final ResourceRef SHOP = new ResourceRef("acme/shop", ResourceKind.PROJECT, 1, "https://gitlab.com/acme/shop");
    private static final ResourceRef DOCS = new ResourceRef("acme/docs", ResourceKind.PROJECT, 2, "https://gitlab.com/acme/docs");

    @Test
    void plusUnionsPermissionsOnAHeldResource() {
        Scope scope = Scope.of(SHOP, List.of("read_project")).plus(SHOP, List.of("push_code"));

        assertEquals(Map.of(SHOP, Set.of("read_project", "push_code")), scope.entries());
    }

    @Test
    void plusAddsAnEntryForANewResource() {
        Scope scope = Scope.of(SHOP, List.of("read_project")).plus(DOCS, List.of("download_code"));

        assertEquals(Map.of(SHOP, Set.of("read_project"), DOCS, Set.of("download_code")), scope.entries());
    }

    @Test
    void plusOfWhatIsHeldChangesNothing() {
        Scope scope = Scope.of(SHOP, List.of("read_project", "push_code"));

        assertEquals(scope, scope.plus(SHOP, List.of("push_code")));
    }

    @Test
    void aRenamedResourceIsTheSameResource() {
        ResourceRef renamed = new ResourceRef("acme/new-shop", ResourceKind.PROJECT, 1, "https://gitlab.com/acme/new-shop");

        Scope scope = Scope.of(SHOP, List.of("read_project")).plus(renamed, List.of("push_code"));

        assertEquals(1, scope.entries().size());
        assertTrue(scope.covers(SHOP, List.of("read_project", "push_code")));
    }

    @Test
    void minusRemovesPermissionsAndDropsEmptyResources() {
        Scope scope = Scope.of(SHOP, List.of("read_project", "push_code")).plus(DOCS, List.of("download_code"));

        Scope less = scope.minus(SHOP, List.of("push_code")).minus(DOCS, List.of("download_code"));

        assertEquals(Map.of(SHOP, Set.of("read_project")), less.entries());
        assertTrue(Scope.of(SHOP, List.of("read_project")).minus(SHOP, List.of("read_project")).isEmpty());
    }

    @Test
    void coversOnlyWhatIsHeldOnThatResource() {
        Scope scope = Scope.of(SHOP, List.of("read_project", "push_code"));

        assertTrue(scope.covers(SHOP, List.of("read_project")));
        assertFalse(scope.covers(SHOP, List.of("read_project", "download_code")));
        assertFalse(scope.covers(DOCS, List.of("read_project")));
    }
}
