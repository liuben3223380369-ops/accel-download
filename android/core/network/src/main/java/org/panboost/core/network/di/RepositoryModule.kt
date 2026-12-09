package org.panboost.core.network.di

import dagger.Binds
import dagger.Module
import dagger.hilt.InstallIn
import dagger.hilt.components.SingletonComponent
import org.panboost.core.domain.AccountRepository
import org.panboost.core.domain.DriveRepository
import org.panboost.core.domain.DriveRepositoryProvider
import org.panboost.core.domain.ShareRepository
import org.panboost.core.network.DriveRepositoryProviderImpl
import org.panboost.core.network.MultiPanCookieStore
import org.panboost.core.network.QuarkDriveRepository
import org.panboost.core.network.XunleiCaptchaProvider
import org.panboost.core.network.XunleiCaptchaRefresher
import org.panboost.core.network.CompositeShareRepository
import org.panboost.core.network.QuarkShareRepository
import javax.inject.Singleton

/** 仓库绑定（第 4 周）：接口→夸克实现。 */
@Module
@InstallIn(SingletonComponent::class)
abstract class RepositoryModule {

    @Binds
    @Singleton
    abstract fun bindDriveRepository(
        impl: QuarkDriveRepository,
    ): DriveRepository

    // v5.0.0：分享链接解析分发（夸克/123/蓝奏）
    @Binds
    @Singleton
    abstract fun bindShareRepository(
        impl: CompositeShareRepository,
    ): ShareRepository

    // v4.3.0：多网盘账号仓库（CookieStore 多网盘化）
    @Binds
    @Singleton
    abstract fun bindAccountRepository(
        impl: MultiPanCookieStore,
    ): AccountRepository

    // v0.4：迅雷网页 captcha 离屏续签器
    @Binds
    @Singleton
    abstract fun bindXunleiCaptchaProvider(
        impl: XunleiCaptchaRefresher,
    ): XunleiCaptchaProvider

    // v7.5.0：panKey → 仓库（下载 Worker 直链过期后回原网盘重解析）
    @Binds
    @Singleton
    abstract fun bindDriveRepositoryProvider(
        impl: DriveRepositoryProviderImpl,
    ): DriveRepositoryProvider
}
