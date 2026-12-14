package com.chrisalvis.rotato.ui

import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxSize
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.rememberScrollState
import androidx.compose.foundation.verticalScroll
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.Hub
import androidx.compose.material3.ElevatedCard
import androidx.compose.material3.ExperimentalMaterial3Api
import androidx.compose.material3.FilterChip
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.MaterialTheme
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.Scaffold
import androidx.compose.material3.Text
import androidx.compose.material3.TopAppBar
import androidx.compose.runtime.Composable
import androidx.compose.runtime.getValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.unit.dp
import androidx.lifecycle.compose.collectAsStateWithLifecycle

@OptIn(ExperimentalMaterial3Api::class)
@Composable
fun DiscoverSourcesSettingsScreen(
    viewModel: HomeViewModel,
    onNavigateBack: () -> Unit,
    onNavigateToSources: () -> Unit = {},
) {
    val discoverBatchSize by viewModel.discoverBatchSize.collectAsStateWithLifecycle()
    val wifiOnlyDiscover by viewModel.wifiOnlyDiscover.collectAsStateWithLifecycle()
    val discoverDataSaver by viewModel.discoverDataSaver.collectAsStateWithLifecycle()
    val strictNeverSources by viewModel.strictNeverSources.collectAsStateWithLifecycle()

    Scaffold(
        topBar = {
            TopAppBar(
                navigationIcon = {
                    IconButton(onClick = onNavigateBack) {
                        Icon(Icons.AutoMirrored.Filled.ArrowBack, contentDescription = "Back")
                    }
                },
                title = { Text("Discover & Sources", fontWeight = FontWeight.Bold) }
            )
        }
    ) { padding ->
        Column(
            modifier = Modifier
                .fillMaxSize()
                .padding(padding)
                .verticalScroll(rememberScrollState())
                .padding(16.dp),
            verticalArrangement = Arrangement.spacedBy(16.dp)
        ) {
            ElevatedCard(modifier = Modifier.fillMaxWidth()) {
                Column(
                    modifier = Modifier
                        .fillMaxWidth()
                        .padding(16.dp),
                    verticalArrangement = Arrangement.spacedBy(20.dp)
                ) {
                    SettingsSection(title = "Sources") {
                        OutlinedButton(
                            onClick = onNavigateToSources,
                            modifier = Modifier.fillMaxWidth()
                        ) {
                            Icon(Icons.Default.Hub, contentDescription = null, modifier = Modifier.size(18.dp))
                            Spacer(Modifier.width(8.dp))
                            Text("Manage Sources")
                        }
                    }

                    SettingsSection(title = "Discover") {
                        Text("Prefetch batch size", style = MaterialTheme.typography.bodyMedium)
                        Text(
                            "Images loaded per scroll page. Higher = more data, fewer load pauses.",
                            style = MaterialTheme.typography.bodySmall,
                            color = MaterialTheme.colorScheme.onSurfaceVariant
                        )
                        Row(horizontalArrangement = Arrangement.spacedBy(8.dp)) {
                            listOf(10 to "Low", 20 to "Medium", 40 to "High").forEach { (size, label) ->
                                FilterChip(
                                    selected = discoverBatchSize == size,
                                    onClick = { viewModel.setDiscoverBatchSize(size) },
                                    label = { Text(label) }
                                )
                            }
                        }
                        SettingsToggleRow(
                            title = "Wi-Fi only",
                            subtitle = "Only load Discover images on Wi-Fi",
                            checked = wifiOnlyDiscover,
                            onCheckedChange = { viewModel.setWifiOnlyDiscover(it) }
                        )
                        SettingsToggleRow(
                            title = "Data saver",
                            subtitle = "On mobile data, show small previews in the grid. Full quality on Wi-Fi.",
                            checked = discoverDataSaver,
                            onCheckedChange = { viewModel.setDiscoverDataSaver(it) }
                        )
                        SettingsToggleRow(
                            title = "Strict Never filtering",
                            subtitle = "While any tag is set to Never, skip Wallhaven, Reddit and photo sources. Their posts have no tags to check, so a blocked image could load.",
                            checked = strictNeverSources,
                            onCheckedChange = { viewModel.setStrictNeverSources(it) }
                        )
                    }

                    DailyPickSettingsSection()
                }
            }
        }
    }
}
