package me.trae.foundation.discord.bot.framework.command;

import me.trae.foundation.injector.api.Injector;
import me.trae.foundation.injector.api.exception.MissingDependencyException;
import org.junit.jupiter.api.AfterEach;
import org.junit.jupiter.api.Test;

import java.util.Set;

import static org.junit.jupiter.api.Assertions.assertEquals;
import static org.junit.jupiter.api.Assertions.assertInstanceOf;
import static org.junit.jupiter.api.Assertions.assertNull;
import static org.junit.jupiter.api.Assertions.assertSame;
import static org.junit.jupiter.api.Assertions.assertThrows;
import static org.junit.jupiter.api.Assertions.assertTrue;
import static org.mockito.Mockito.doReturn;
import static org.mockito.Mockito.spy;

final class CommandServiceTest {

    private final CommandService commandService = new CommandService();

    @AfterEach
    void removeParentBindings() {
        Injector.INSTANCE.unprovide(Root.class);
        Injector.INSTANCE.unprovide(Branch.class);
        Injector.INSTANCE.unprovide(Leaf.class);
        Injector.INSTANCE.unprovide(NonCommandParent.class);
    }

    @Test
    void resolvesRootsSubcommandsAndGroupedSubcommandsCaseInsensitively() {
        final Root root = new Root();
        final Branch status = new Branch("status");
        final Branch group = new Branch("server");
        final Leaf restart = new Leaf();

        this.registerTree(root, status, group, restart);

        this.commandService.build();

        assertSame(root, this.commandService.resolveCommand("AdMiN", null, null));
        assertSame(status, this.commandService.resolveCommand("AdMiN", null, "StAtUs"));
        assertSame(restart, this.commandService.resolveCommand("AdMiN", "SeRvEr", "ReStArT"));
        assertNull(this.commandService.resolveCommand("unknown", null, null));
        assertNull(this.commandService.resolveCommand("admin", null, "unknown"));
        assertNull(this.commandService.resolveCommand("admin", "unknown", "restart"));
        assertNull(this.commandService.resolveCommand("admin", "server", "unknown"));
    }

    @Test
    void rejectsDuplicateSiblingLabelsIgnoringCase() {
        final Root root = new Root();

        Injector.INSTANCE.provide(Root.class, root);

        this.commandService.register(root);
        this.commandService.register(new Branch("status"));
        this.commandService.register(new Branch("STATUS"));

        final IllegalStateException exception = assertThrows(IllegalStateException.class, this.commandService::build);

        assertTrue(exception.getMessage().contains("both use the label STATUS"));
    }

    @Test
    void rejectsACommandWhenTheInjectorCannotResolveItsParent() {
        this.commandService.register(new Leaf());

        final IllegalStateException exception = assertThrows(IllegalStateException.class, this.commandService::build);

        assertEquals("restart declares %s as its parent, which the injector cannot resolve".formatted(Branch.class.getName()), exception.getMessage());
        assertInstanceOf(MissingDependencyException.class, exception.getCause());
    }

    @Test
    void wrapsAnUnboundAncestorOfAParentOutsideTheService() {
        Injector.INSTANCE.provide(Branch.class, new Branch("server"));

        this.commandService.register(new Leaf());

        final IllegalStateException exception = assertThrows(IllegalStateException.class, this.commandService::build);

        assertEquals("server declares %s as its parent, which the injector cannot resolve".formatted(Root.class.getName()), exception.getMessage());
        assertInstanceOf(MissingDependencyException.class, exception.getCause());
    }

    @Test
    void rejectsAParentThatResolvesToAnObjectOtherThanACommand() {
        final Command<?> command = spy(new TestCommand<NonCommandParent>("status") {});

        doReturn(false).when(command).isRoot();

        Injector.INSTANCE.provide(NonCommandParent.class, new NonCommandParent());

        this.commandService.register(command);

        final IllegalStateException exception = assertThrows(IllegalStateException.class, this.commandService::build);

        assertEquals("status declares %s as its parent, which is not a command".formatted(NonCommandParent.class.getName()), exception.getMessage());
        assertNull(exception.getCause());
    }

    @Test
    void rejectsACommandWhoseRootIsBeyondTheDepthLimit() {
        final Branch status = new Branch("status");
        final Branch group = new Branch("server");
        final Leaf restart = new Leaf();

        this.registerTree(new Root(), status, group, restart);

        Injector.INSTANCE.provide(Leaf.class, restart);

        this.commandService.register(new TestCommand<Leaf>("details") {});

        final IllegalStateException exception = assertThrows(IllegalStateException.class, this.commandService::build);

        assertTrue(exception.getMessage().contains("details has no root within the maximum command depth of 3"));
    }

    @Test
    void rebuildingClearsOldChildEntriesAndRelinksTheSameCommands() {
        final Root root = new Root();
        final Branch status = new Branch("status");
        final Branch group = new Branch("server");
        final Leaf restart = new Leaf();

        this.registerTree(root, status, group, restart);

        this.commandService.build();

        root.getChildCommandMap().put("stale", status);
        group.getChildCommandMap().put("stale", restart);

        this.commandService.build();

        assertEquals(Set.of("status", "server"), root.getChildCommandMap().keySet());
        assertEquals(Set.of("restart"), group.getChildCommandMap().keySet());
        assertSame(root, this.commandService.resolveCommand("admin", null, null));
        assertSame(status, this.commandService.resolveCommand("admin", null, "status"));
        assertSame(restart, this.commandService.resolveCommand("admin", "server", "restart"));
    }

    private void registerTree(final Root root, final Branch status, final Branch group, final Leaf restart) {
        Injector.INSTANCE.provide(Root.class, root);
        Injector.INSTANCE.provide(Branch.class, group);

        this.commandService.register(restart);
        this.commandService.register(group);
        this.commandService.register(status);
        this.commandService.register(root);
    }

    private static final class Root extends TestCommand<Object> {

        private Root() {
            super("admin");
        }
    }

    private static final class Branch extends TestCommand<Root> {

        private Branch(final String label) {
            super(label);
        }
    }

    private static final class Leaf extends TestCommand<Branch> {

        private Leaf() {
            super("restart");
        }
    }

    private static final class NonCommandParent {

    }
}