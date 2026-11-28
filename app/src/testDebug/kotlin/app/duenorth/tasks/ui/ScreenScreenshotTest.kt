package app.duenorth.tasks.ui

import android.app.Application
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Row
import androidx.compose.runtime.Composable
import androidx.compose.runtime.collectAsState
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.test.ExperimentalTestApi
import androidx.compose.ui.test.hasContentDescription
import androidx.compose.ui.test.hasTestTag
import androidx.compose.ui.test.hasText
import androidx.compose.ui.test.junit4.createComposeRule
import androidx.compose.ui.test.onNodeWithText
import androidx.compose.ui.test.onRoot
import androidx.compose.ui.test.performClick
import androidx.compose.ui.test.performTextInput
import androidx.compose.ui.test.performTouchInput
import androidx.compose.ui.test.swipeLeft
import androidx.compose.ui.unit.dp
import androidx.lifecycle.SavedStateHandle
import androidx.room.Room
import androidx.test.core.app.ApplicationProvider
import app.duenorth.tasks.data.db.DueNorthDatabase
import app.duenorth.tasks.data.db.SyncLogEntity
import app.duenorth.tasks.data.db.SyncLogType
import app.duenorth.tasks.data.repo.AccountRepository
import app.duenorth.tasks.data.repo.SyncLogRepository
import app.duenorth.tasks.data.repo.TaskRepository
import app.duenorth.tasks.data.repo.TemplateRepository
import app.duenorth.tasks.demo.DemoSeeder
import app.duenorth.tasks.design.components.MetroCheckBox
import app.duenorth.tasks.design.components.MetroDialogContent
import app.duenorth.tasks.design.components.MetroText
import app.duenorth.tasks.design.theme.MetroTheme
import app.duenorth.tasks.provider.api.ProviderKind
import app.duenorth.tasks.provider.fake.FakeProvider
import app.duenorth.tasks.settings.testListOrder
import app.duenorth.tasks.settings.testListShades
import app.duenorth.tasks.settings.testPinnedLists
import app.duenorth.tasks.sync.ListHolds
import app.duenorth.tasks.ui.account.AccountScreen
import app.duenorth.tasks.ui.account.SyncAccountActions
import app.duenorth.tasks.ui.account.SyncAccountContent
import app.duenorth.tasks.ui.account.SyncAccountUiState
import app.duenorth.tasks.ui.common.ServiceFeatures
import app.duenorth.tasks.ui.detail.TaskDetailContent
import app.duenorth.tasks.ui.detail.TaskDetailViewModel
import app.duenorth.tasks.ui.home.HomeActions
import app.duenorth.tasks.ui.home.HomeContent
import app.duenorth.tasks.ui.home.HomeViewModel
import app.duenorth.tasks.ui.home.ListRowUi
import app.duenorth.tasks.ui.list.ListContent
import app.duenorth.tasks.ui.list.ListViewModel
import app.duenorth.tasks.ui.order.ReorderListsContent
import app.duenorth.tasks.ui.order.ReorderListsUiState
import app.duenorth.tasks.ui.search.SearchScreen
import app.duenorth.tasks.ui.search.SearchViewModel
import app.duenorth.tasks.ui.synclog.SyncLogContent
import app.duenorth.tasks.ui.synclog.SyncLogViewModel
import com.github.takahirom.roborazzi.captureRoboImage
import java.time.Clock
import java.time.Instant
import java.time.ZoneOffset
import kotlinx.coroutines.flow.first
import kotlinx.coroutines.runBlocking
import org.junit.After
import org.junit.Before
import org.junit.Rule
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config
import org.robolectric.annotation.GraphicsMode

/** Pictures of every M2 screen on the demo account, light and dark, for review (CI uploads them). */
@OptIn(ExperimentalTestApi::class)
@RunWith(RobolectricTestRunner::class)
@GraphicsMode(GraphicsMode.Mode.NATIVE)
@Config(application = Application::class, qualifiers = "w411dp-h891dp-xxhdpi")
class ScreenScreenshotTest {
    @get:Rule
    val compose = createComposeRule()

    private val clock = Clock.fixed(Instant.parse("2026-10-05T09:00:00Z"), ZoneOffset.UTC)
    private lateinit var db: DueNorthDatabase
    private lateinit var tasks: TaskRepository
    private lateinit var accounts: AccountRepository
    private lateinit var features: ServiceFeatures

    @Before
    fun setUp() {
        val context = ApplicationProvider.getApplicationContext<Application>()
        db = Room.inMemoryDatabaseBuilder(context, DueNorthDatabase::class.java).allowMainThreadQueries().build()
        tasks = TaskRepository(db, clock)
        accounts = AccountRepository(db)
        // The demo provider has the importance star, like Microsoft To Do.
        features = ServiceFeatures(accounts) { FakeProvider() }
        runBlocking { DemoSeeder(accounts, tasks, clock).connect() }
    }

    @After
    fun tearDown() {
        closeAfterViewModels(db)
    }

    @Test
    fun homeTodayLight() = home(dark = false)

    @Test
    fun homeTodayDark() = home(dark = true)

    @Test
    fun homeLists() {
        home(dark = false, name = null)
        compose.onNode(hasTestTag("today")).performTouchInput { swipeLeft() }
        compose.waitUntilAtLeastOneExists(hasText("next: Call the vet"), TIMEOUT)
        compose.mainClock.advanceTimeBy(2_000)
        snap("home_lists", dark = false)
    }

    @Test
    fun listLight() = list(dark = false)

    @Test
    fun listDark() = list(dark = true)

    @Test
    fun listReorderLight() = list(dark = false, reorder = true)

    @Test
    fun listReorderDark() = list(dark = true, reorder = true)

    @Test
    fun stepsReorderLight() = detail(dark = false, reorder = true)

    @Test
    fun stepsReorderDark() = detail(dark = true, reorder = true)

    @Test
    fun reorderListsLight() = reorderLists(dark = false)

    @Test
    fun reorderListsDark() = reorderLists(dark = true)

    @Test
    fun taskDetailLight() = detail(dark = false)

    @Test
    fun taskDetailDark() = detail(dark = true)

    @Test
    fun taskDetailEditingLight() = detail(dark = false, editing = true)

    @Test
    fun taskDetailEditingDark() = detail(dark = true, editing = true)

    @Test
    fun search() {
        val viewModel = track(SearchViewModel(tasks, features, clock))
        show(dark = false) { SearchScreen(onOpenTask = {}, viewModel = viewModel) }
        compose.onNode(hasTestTag("search field")).performTextInput("the")
        compose.waitUntilAtLeastOneExists(hasText("Water the plants"), TIMEOUT)
        snap("search", dark = false)
    }

    @Test
    fun account() = account(dark = false)

    @Test
    fun accountDark() = account(dark = true)

    private fun account(dark: Boolean) {
        show(dark) {
            AccountScreen(demoAvailable = true, connecting = null, error = null, isConfigured = { true }, onPick = {})
        }
        snap("account", dark)
    }

    // Todoist (spec 013): picking it, the page once connected, and the switch from Microsoft To Do.

    @Test
    fun accountTodoistSigningInLight() = accountTodoist(dark = false)

    @Test
    fun accountTodoistSigningInDark() = accountTodoist(dark = true)

    private fun accountTodoist(dark: Boolean) {
        show(dark) {
            AccountScreen(
                demoAvailable = false,
                connecting = ProviderKind.TODOIST,
                error = null,
                isConfigured = { true },
                onPick = {}
            )
        }
        snap("account_todoist_signing_in", dark)
    }

    @Test
    fun accountTodoistErrorLight() = accountTodoistError(dark = false)

    @Test
    fun accountTodoistErrorDark() = accountTodoistError(dark = true)

    private fun accountTodoistError(dark: Boolean) {
        show(dark) {
            AccountScreen(
                demoAvailable = false,
                connecting = null,
                error = "Couldn't sign in to Todoist. Try again.\nTodoist sign-in was closed",
                isConfigured = { true },
                onPick = {}
            )
        }
        snap("account_todoist_error", dark)
    }

    @Test
    fun syncAccountTodoistLight() = syncAccount(dark = false, provider = ProviderKind.TODOIST)

    @Test
    fun syncAccountTodoistDark() = syncAccount(dark = true, provider = ProviderKind.TODOIST)

    @Test
    fun switchToTodoistLight() = switchToTodoist(dark = false)

    @Test
    fun switchToTodoistDark() = switchToTodoist(dark = true)

    private fun switchToTodoist(dark: Boolean) {
        show(dark) {
            SyncAccountContent(
                state = SyncAccountUiState(
                    loading = false,
                    provider = ProviderKind.MICROSOFT,
                    signedInAs = "you@outlook.com"
                ),
                demoAvailable = false,
                isConfigured = { true },
                onInterval = {},
                onWifiOnly = {},
                onSyncNow = {},
                actions = SyncAccountActions(switchTo = { _, _ -> }, signOut = {})
            )
        }
        compose.onNodeWithText("Todoist").performClick()
        compose.waitUntilAtLeastOneExists(hasText("switch to Todoist?"), TIMEOUT)
        snap("switch_to_todoist", dark)
    }

    @Test
    fun syncAccountLight() = syncAccount(dark = false)

    @Test
    fun syncAccountDark() = syncAccount(dark = true)

    /** "This phone only" (spec 010): no sync settings, no sync button. */
    @Test
    fun syncAccountLocalLight() = syncAccount(dark = false, provider = ProviderKind.LOCAL)

    @Test
    fun syncAccountLocalDark() = syncAccount(dark = true, provider = ProviderKind.LOCAL)

    /** Leaving "this phone only": the copy box under the message (spec 010 FR-705). */
    @Test
    fun switchFromPhoneLight() = switchFromPhone(dark = false)

    @Test
    fun switchFromPhoneDark() = switchFromPhone(dark = true)

    private fun switchFromPhone(dark: Boolean) {
        show(dark) {
            MetroDialogContent(
                title = "switch to Google Tasks?",
                message = "Your lists and tasks on this phone are copied to Google Tasks and sync with it from now " +
                    "on. Your templates stay on this phone.",
                confirmLabel = "switch",
                onConfirm = {},
                dismissLabel = "cancel",
                onDismiss = {},
                extra = {
                    Row(
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(12.dp)
                    ) {
                        MetroCheckBox(checked = true, onCheckedChange = null)
                        MetroText("copy my lists and tasks to Google Tasks", MetroTheme.typography.body)
                    }
                }
            )
        }
        snap("switch_from_phone", dark)
    }

    private fun syncAccount(dark: Boolean, provider: ProviderKind = ProviderKind.GOOGLE) {
        val local = provider == ProviderKind.LOCAL
        val state = SyncAccountUiState(
            loading = false,
            provider = provider,
            signedInAs = if (local) "this phone" else "you@example.com",
            storesOrder = provider == ProviderKind.TODOIST,
            pendingChanges = if (local) 0 else 3
        )
        show(dark) {
            SyncAccountContent(
                state = state,
                demoAvailable = true,
                isConfigured = { it != ProviderKind.MICROSOFT },
                onInterval = {},
                onWifiOnly = {},
                onSyncNow = {},
                actions = SyncAccountActions(switchTo = { _, _ -> }, signOut = {})
            )
        }
        val name = when (provider) {
            ProviderKind.LOCAL -> "sync_account_local"
            ProviderKind.TODOIST -> "sync_account_todoist"
            else -> "sync_account"
        }
        snap(name, dark)
    }

    @Test
    fun syncLogLight() = syncLog(dark = false)

    @Test
    fun syncLogDark() = syncLog(dark = true)

    @Test
    fun syncLogEmpty() {
        val viewModel = track(SyncLogViewModel(SyncLogRepository(db), clock))
        show(dark = false) {
            val state by viewModel.state.collectAsState()
            SyncLogContent(state, onClear = {})
        }
        compose.waitUntilAtLeastOneExists(hasText("Nothing here", substring = true), TIMEOUT)
        snap("sync_log_empty", dark = false)
    }

    private fun syncLog(dark: Boolean) {
        val now = clock.instant()
        val replacedJson = """{"title":"Book the dentist","notes":"Ask for a Friday morning slot",""" +
            """"dueDate":"2026-10-08","completed":false,"steps":[{"title":"Find the insurance card",""" +
            """"done":true},{"title":"Call before noon","done":false}]}"""
        val entries = listOf(
            SyncLogEntity(
                at = now.minusSeconds(25 * 60),
                type = SyncLogType.CONFLICT,
                summary = "“Book the dentist” changed here and elsewhere; kept the newer version from your account",
                losingVersionJson = replacedJson
            ),
            SyncLogEntity(
                at = now.minusSeconds(2 * 3600),
                type = SyncLogType.RECOVERED,
                summary = "“Pay water bill” was deleted elsewhere but had changes here, so it was put back"
            ),
            SyncLogEntity(
                at = now.minusSeconds(20 * 3600),
                type = SyncLogType.ERROR,
                summary = "Gave up on a change after 5 tries: the service said the list is read-only"
            ),
            SyncLogEntity(
                at = now.minusSeconds(21 * 3600),
                type = SyncLogType.CONFLICT,
                summary = "List renamed here and elsewhere; kept “Groceries” over “Shopping”"
            )
        )
        runBlocking { entries.forEach { db.syncLogDao().insert(it) } }
        val viewModel = track(SyncLogViewModel(SyncLogRepository(db), clock))
        val firstId = runBlocking { db.syncLogDao().observeAll().first().first().id }
        show(dark) {
            val state by viewModel.state.collectAsState()
            SyncLogContent(state, onClear = {}, initiallyOpen = listOf(firstId))
        }
        compose.waitUntilAtLeastOneExists(hasText("Call before noon"), TIMEOUT)
        snap("sync_log", dark)
    }

    private fun home(dark: Boolean, name: String? = "home_today") {
        val viewModel =
            track(
                HomeViewModel(
                    tasks,
                    TemplateRepository(db, tasks, clock),
                    accounts,
                    features,
                    ListHolds(),
                    testListOrder(tasks, accounts),
                    testPinnedLists(tasks, accounts),
                    clock
                )
            )
        val actions = HomeActions(openTask = {}, openList = {}, search = {})
        show(dark) {
            val state by viewModel.state.collectAsState()
            HomeContent(state, viewModel, actions)
        }
        compose.waitUntilAtLeastOneExists(hasText("Pay water bill"), TIMEOUT)
        if (name != null) snap(name, dark)
    }

    private fun reorderLists(dark: Boolean) {
        val state = ReorderListsUiState(
            loading = false,
            lists = listOf(
                ListRowUi("1", "Errands", 3, null),
                ListRowUi("2", "Home", 2, null),
                ListRowUi("3", "Work", 5, null),
                ListRowUi("4", "Groceries", 0, null)
            )
        )
        show(dark) { ReorderListsContent(state, onMove = {}, onDone = {}) }
        compose.waitUntilAtLeastOneExists(hasText("this order is kept on this phone"), TIMEOUT)
        snap("reorder_lists", dark)
    }

    private fun list(dark: Boolean, reorder: Boolean = false) {
        val id = runBlocking { tasks.listSummaries().first().first { it.title == "Errands" }.localId }
        val viewModel =
            track(
                ListViewModel(
                    SavedStateHandle(mapOf("id" to id)),
                    tasks,
                    TemplateRepository(db, tasks, clock),
                    testListShades(tasks, accounts),
                    accounts,
                    features,
                    ListHolds(),
                    testListOrder(tasks, accounts),
                    testPinnedLists(tasks, accounts),
                    clock
                )
            )
        viewModel.toggleCompletedGroup()
        if (reorder) viewModel.startReorder()
        show(dark) {
            val state by viewModel.state.collectAsState()
            ListContent(state, viewModel, onOpenTask = {})
        }
        compose.waitUntilAtLeastOneExists(
            hasText(if (reorder) "completed tasks stay where they are" else "Mail the birthday card"),
            TIMEOUT
        )
        snap(if (reorder) "list_reorder" else "list", dark)
    }

    private fun detail(dark: Boolean, reorder: Boolean = false, editing: Boolean = false) {
        val id = runBlocking { tasks.tasksDueBy(clock.instant().atZone(clock.zone).toLocalDate().plusDays(1)).first() }
            .first { it.task.title == "Call the vet" }.task.localId
        val viewModel = track(
            TaskDetailViewModel(
                SavedStateHandle(mapOf("id" to id)),
                tasks,
                features,
                ListHolds(),
                testListOrder(tasks, accounts),
                accounts,
                clock
            )
        )
        show(dark) {
            val state by viewModel.state.collectAsState()
            TaskDetailContent(state, viewModel, animatedScope = null)
        }
        compose.waitUntilAtLeastOneExists(hasText("Check Thursday afternoon"), TIMEOUT)
        if (reorder) {
            viewModel.startReorder()
            compose.waitUntilAtLeastOneExists(hasText("drag a step to move it"), TIMEOUT)
        }
        if (editing) {
            // The title open for editing, save lit, and the bar opened to show its labels and menu.
            compose.onNode(hasText("Call the vet")).performClick()
            compose.onNode(hasContentDescription("more")).performClick()
        }
        snap(
            when {
                reorder -> "steps_reorder"
                editing -> "task_detail_editing"
                else -> "task_detail"
            },
            dark
        )
    }

    private fun show(dark: Boolean, content: @Composable () -> Unit) {
        compose.setContent { MetroTheme(darkTheme = dark) { content() } }
    }

    private fun snap(name: String, dark: Boolean) {
        compose.waitForIdle()
        compose.onRoot().captureRoboImage(
            "build/outputs/roborazzi/screens/${name}_${if (dark) "dark" else "light"}.png"
        )
    }

    private companion object {
        const val TIMEOUT = 5_000L
    }
}
