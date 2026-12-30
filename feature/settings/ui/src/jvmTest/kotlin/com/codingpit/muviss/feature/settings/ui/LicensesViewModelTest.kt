package com.codingpit.muviss.feature.settings.ui

import com.codingpit.muviss.feature.settings.domain.LicenseSort
import com.codingpit.muviss.feature.settings.domain.OssLicense
import kotlin.test.Test
import kotlin.test.assertEquals
import kotlin.test.assertFalse
import kotlin.test.assertNull
import kotlin.test.assertTrue

class LicensesViewModelTest {

    private val apache = "Apache License 2.0"
    private val mit = "MIT License"

    private val all = listOf(
        OssLicense("io.ktor", "ktor-client-core", "Ktor Client Core", apache, null),
        OssLicense("org.slf4j", "slf4j-api", "SLF4J API Module", mit, null),
        OssLicense("androidx.compose.ui", "ui", "Compose UI", apache, null),
    )

    private fun viewModel() = LicensesViewModel(all)

    @Test
    fun mit_and_mit_license_are_one_choice_and_one_name() {
        val spelledShort = listOf(
            OssLicense("org.slf4j", "slf4j-api", "SLF4J API Module", "MIT", null),
            OssLicense("io.ktor", "ktor-client-core", "Ktor Client Core", "MIT License", null),
        )
        val vm = LicensesViewModel(spelledShort)
        assertEquals(listOf("MIT License"), vm.state.value.licenses)
        assertEquals(listOf("MIT License", "MIT License"), vm.state.value.shown.map { it.licenseName })

        vm.onLicense("MIT License")
        assertEquals(2, vm.state.value.shown.size)
    }

    @Test
    fun starts_with_every_entry_in_name_order_and_the_license_choices() {
        val state = viewModel().state.value
        assertEquals(listOf("Compose UI", "Ktor Client Core", "SLF4J API Module"), state.shown.map { it.name })
        assertEquals(listOf(apache, mit), state.licenses)
        assertFalse(state.query.isFiltered)
    }

    @Test
    fun typing_narrows_the_list_and_each_change_re_derives_it() {
        val vm = viewModel()
        vm.onSearch("ktor")
        assertEquals(listOf("Ktor Client Core"), vm.state.value.shown.map { it.name })
        vm.onSearch("")
        assertEquals(3, vm.state.value.shown.size)
    }

    @Test
    fun license_filter_and_search_combine() {
        val vm = viewModel()
        vm.onLicense(apache)
        vm.onSearch("ui")
        assertEquals(listOf("Compose UI"), vm.state.value.shown.map { it.name })
        assertTrue(vm.state.value.query.isFiltered)
    }

    @Test
    fun selecting_a_license_then_null_clears_the_filter() {
        val vm = viewModel()
        vm.onLicense(mit)
        assertEquals(1, vm.state.value.shown.size)
        vm.onLicense(null)
        assertNull(vm.state.value.query.license)
        assertEquals(3, vm.state.value.shown.size)
    }

    @Test
    fun sort_changes_order_without_touching_the_filters() {
        val vm = viewModel()
        vm.onSearch("o")
        vm.onSort(LicenseSort.NAME_DESC)
        assertEquals(LicenseSort.NAME_DESC, vm.state.value.query.sort)
        assertEquals("o", vm.state.value.query.text)
        assertEquals(
            vm.state.value.shown.map { it.name }.sortedByDescending { it.lowercase() },
            vm.state.value.shown.map { it.name },
        )
    }

    @Test
    fun clear_removes_search_and_license_but_keeps_the_chosen_order() {
        val vm = viewModel()
        vm.onSearch("zzz")
        vm.onLicense(mit)
        vm.onSort(LicenseSort.LICENSE_DESC)
        vm.onClearFilters()
        val state = vm.state.value
        assertFalse(state.query.isFiltered)
        assertEquals(LicenseSort.LICENSE_DESC, state.query.sort)
        assertEquals(3, state.shown.size)
    }
}
