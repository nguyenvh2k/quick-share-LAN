package me.meocoder.quickshare.ui.home

import android.net.Uri
import kotlinx.coroutines.flow.MutableStateFlow
import me.meocoder.quickshare.data.TransferRepository
import me.meocoder.quickshare.model.TransferUi
import org.junit.Assert.*
import org.junit.Test

class HomeViewModelTest {
    private class FakeRepository : TransferRepository {
        override val state = MutableStateFlow(TransferUi())
        var storedName = "Vivo"
        val actions = mutableListOf<String>()
        override fun deviceName() = storedName
        override fun rename(name: String) { storedName = name.trim() }
        override suspend fun selectFiles(uris: List<Uri>) {}
        override fun clearFiles() { actions.add("clear") }
        override fun start() { actions.add("start") }
        override fun stop() { actions.add("stop") }
        override fun send(peerId: String) { actions.add("send:$peerId") }
        override fun cancel() { actions.add("cancel") }
        override fun confirm(accepted: Boolean) { actions.add("confirm:$accepted") }
        override fun report(message: String) { state.value = state.value.copy(message = message) }
    }
    @Test fun nameUsesRepositoryNormalizationAndIgnoresBlankInput() {
        val repository = FakeRepository()
        val vm = HomeViewModel(repository)
        vm.rename("  My Vivo  ")
        assertEquals("My Vivo", vm.name.value)
        assertEquals(repository.storedName, vm.name.value)
        vm.rename("  ")
        assertEquals("My Vivo", vm.name.value)
    }
    @Test fun recreatedViewModelObservesOngoingServiceState() {
        val repository = FakeRepository()
        val first = HomeViewModel(repository)
        repository.state.value = TransferUi(busy = true, bytes = 500, total = 1000)
        val recreated = HomeViewModel(repository)
        assertTrue(recreated.uiState.value.busy)
        assertEquals(first.uiState.value, recreated.uiState.value)
        repository.report("Disconnected")
        assertEquals("Disconnected", recreated.uiState.value.message)
    }
    @Test fun userActionsPreservePeerAndConsent() {
        val repository = FakeRepository()
        val vm = HomeViewModel(repository)
        vm.start(); vm.send("peer-42"); vm.confirm(false); vm.cancel(); vm.stop(); vm.clearFiles()
        assertEquals(listOf("start", "send:peer-42", "confirm:false", "cancel", "stop", "clear"), repository.actions)
    }
}
