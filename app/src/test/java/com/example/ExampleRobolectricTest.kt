package com.example

import android.content.Context
import android.net.Network
import androidx.test.core.app.ApplicationProvider
import com.example.network.EventSeverity
import com.example.network.HostEventLogger
import com.example.network.ProxyServer
import com.example.network.UpstreamNetworkProvider
import org.junit.Assert.assertEquals
import org.junit.Assert.assertTrue
import org.junit.Test
import org.junit.runner.RunWith
import org.robolectric.RobolectricTestRunner
import org.robolectric.annotation.Config

@RunWith(RobolectricTestRunner::class)
@Config(sdk = [36])
class ExampleRobolectricTest {

  @Test
  fun `read string from context`() {
    val context = ApplicationProvider.getApplicationContext<Context>()
    val appName = context.getString(R.string.app_name)
    assertEquals("RelayLink", appName)
  }

  @Test
  fun `proxy server rejects loopback bind host`() {
    val dummyProvider = object : UpstreamNetworkProvider {
      override fun getWifiExitNetwork(): Network? = null
      override fun getFallbackCellularNetwork(): Network? = null
      override fun isCellularFallbackAllowed(): Boolean = false
      override fun getExitNetworkDescription(): String = "None"
    }
    val logger = HostEventLogger()
    val proxy = ProxyServer(dummyProvider, logger)
    val result = proxy.start("127.0.0.1", 8080)
    assertTrue(result.isFailure)
    assertTrue(logger.events.value.any { it.severity == EventSeverity.ERROR })
  }

  @Test
  fun `host event logger records and clears events`() {
    val logger = HostEventLogger()
    logger.log("P2P", "P2P 已激活", EventSeverity.SUCCESS)
    logger.log("PROXY", "代理正在端口 8080 运行", EventSeverity.INFO)
    assertEquals(2, logger.events.value.size)

    logger.clear()
    assertTrue(logger.events.value.isEmpty())
  }
}
