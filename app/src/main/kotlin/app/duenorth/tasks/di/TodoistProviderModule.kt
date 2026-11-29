package app.duenorth.tasks.di

import android.content.Context
import app.duenorth.tasks.BuildConfig
import app.duenorth.tasks.provider.api.ProviderKind
import app.duenorth.tasks.provider.api.TaskProvider
import app.duenorth.tasks.provider.todoist.TodoistProvider
import app.duenorth.tasks.provider.todoist.auth.TodoistConfig
import dagger.Module
import dagger.Provides
import dagger.hilt.InstallIn
import dagger.hilt.android.qualifiers.ApplicationContext
import dagger.hilt.components.SingletonComponent
import dagger.multibindings.IntoMap
import javax.inject.Singleton

/** Todoist (spec 013). Its client ID and secret come from local.properties or CI secrets, never git. */
@Module
@InstallIn(SingletonComponent::class)
object TodoistProviderModule {
    @Provides
    @Singleton
    @IntoMap
    @ProviderKindKey(ProviderKind.TODOIST)
    fun todoist(@ApplicationContext context: Context): TaskProvider = TodoistProvider.create(
        context,
        TodoistConfig(
            clientId = BuildConfig.TODOIST_CLIENT_ID,
            clientSecret = BuildConfig.TODOIST_CLIENT_SECRET,
            redirectUri = BuildConfig.TODOIST_REDIRECT_URI
        )
    )
}
