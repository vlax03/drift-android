package com.drift.recorder.ui

import androidx.compose.foundation.BorderStroke
import androidx.compose.foundation.background
import androidx.compose.foundation.clickable
import androidx.compose.foundation.layout.Arrangement
import androidx.compose.foundation.layout.Box
import androidx.compose.foundation.layout.Column
import androidx.compose.foundation.layout.PaddingValues
import androidx.compose.foundation.layout.Row
import androidx.compose.foundation.layout.Spacer
import androidx.compose.foundation.layout.fillMaxWidth
import androidx.compose.foundation.layout.height
import androidx.compose.foundation.layout.heightIn
import androidx.compose.foundation.layout.padding
import androidx.compose.foundation.layout.size
import androidx.compose.foundation.layout.width
import androidx.compose.foundation.lazy.LazyColumn
import androidx.compose.foundation.lazy.items
import androidx.compose.foundation.shape.RoundedCornerShape
import androidx.compose.material.icons.Icons
import androidx.compose.material.icons.automirrored.filled.ArrowBack
import androidx.compose.material.icons.filled.ChevronRight
import androidx.compose.material.icons.filled.CreateNewFolder
import androidx.compose.material.icons.filled.Folder
import androidx.compose.material.icons.filled.FolderShared
import androidx.compose.material3.AlertDialog
import androidx.compose.material3.Button
import androidx.compose.material3.ButtonDefaults
import androidx.compose.material3.CircularProgressIndicator
import androidx.compose.material3.HorizontalDivider
import androidx.compose.material3.Icon
import androidx.compose.material3.IconButton
import androidx.compose.material3.OutlinedButton
import androidx.compose.material3.OutlinedTextField
import androidx.compose.material3.OutlinedTextFieldDefaults
import androidx.compose.material3.Surface
import androidx.compose.material3.Text
import androidx.compose.material3.TextButton
import androidx.compose.runtime.Composable
import androidx.compose.runtime.LaunchedEffect
import androidx.compose.runtime.getValue
import androidx.compose.runtime.mutableStateListOf
import androidx.compose.runtime.mutableStateOf
import androidx.compose.runtime.remember
import androidx.compose.runtime.rememberCoroutineScope
import androidx.compose.runtime.setValue
import androidx.compose.ui.Alignment
import androidx.compose.ui.Modifier
import androidx.compose.ui.text.font.FontFamily
import androidx.compose.ui.text.font.FontWeight
import androidx.compose.ui.text.style.TextOverflow
import androidx.compose.ui.unit.dp
import androidx.compose.ui.unit.sp
import com.drift.recorder.sync.DriveFolderItem
import com.drift.recorder.sync.GoogleDriveApiClient
import kotlinx.coroutines.launch

/**
 * Interactive in-app Google Drive browser allowing each user to create or choose a project
 * folder inside their own Google Drive using Google's privacy-first `drive.file` scope.
 */
@Composable
fun GoogleDriveFolderPickerDialog(
    accountEmail: String,
    accessToken: String,
    onDismiss: () -> Unit,
    onFolderSelected: (folderId: String, folderPath: String) -> Unit
) {
    val scope = rememberCoroutineScope()
    val pathStack = remember {
        mutableStateListOf(
            DriveFolderItem(
                id = GoogleDriveApiClient.ROOT_FOLDER_ID,
                name = GoogleDriveApiClient.ROOT_FOLDER_NAME
            )
        )
    }
    var folders by remember { mutableStateOf<List<DriveFolderItem>>(emptyList()) }
    var isLoading by remember { mutableStateOf(true) }
    var errorMessage by remember { mutableStateOf<String?>(null) }
    var showNewFolderInput by remember { mutableStateOf(false) }
    var newFolderName by remember { mutableStateOf("") }
    var isCreatingFolder by remember { mutableStateOf(false) }

    val currentFolder = pathStack.last()
    val currentPathDisplay = pathStack.joinToString(" / ") { it.name }

    fun loadCurrentFolder() {
        isLoading = true
        errorMessage = null
        scope.launch {
            runCatching {
                GoogleDriveApiClient.listFolders(accessToken, currentFolder.id)
            }.onSuccess { list ->
                folders = list
            }.onFailure { err ->
                errorMessage = err.message ?: "Could not load Google Drive folders"
            }
            isLoading = false
        }
    }

    fun createAndEnterFolder(name: String) {
        val targetName = name.trim()
        if (targetName.isEmpty() || isCreatingFolder) return
        isCreatingFolder = true
        errorMessage = null
        scope.launch {
            runCatching {
                GoogleDriveApiClient.createFolder(
                    accessToken = accessToken,
                    name = targetName,
                    parentId = currentFolder.id
                )
            }.onSuccess { created ->
                newFolderName = ""
                showNewFolderInput = false
                pathStack.add(created)
            }.onFailure { err ->
                errorMessage = err.message ?: "Failed to create folder"
            }
            isCreatingFolder = false
        }
    }

    LaunchedEffect(currentFolder.id) {
        loadCurrentFolder()
    }

    AlertDialog(
        onDismissRequest = onDismiss,
        containerColor = DriftColors.CanvasWhite,
        title = {
            Column(verticalArrangement = Arrangement.spacedBy(2.dp)) {
                Text(
                    text = "Select Drive Project Location",
                    color = DriftColors.InkBlack,
                    fontSize = 16.sp,
                    fontWeight = FontWeight.Bold
                )
                Text(
                    text = accountEmail,
                    color = DriftColors.BlueInk,
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Medium,
                    maxLines = 1,
                    overflow = TextOverflow.Ellipsis
                )
            }
        },
        text = {
            Column(
                modifier = Modifier.fillMaxWidth(),
                verticalArrangement = Arrangement.spacedBy(8.dp)
            ) {
                // Current folder breadcrumb + back button + new folder button
                Surface(
                    color = DriftColors.IceWash.copy(alpha = 0.65f),
                    shape = RoundedCornerShape(10.dp),
                    modifier = Modifier.fillMaxWidth()
                ) {
                    Row(
                        modifier = Modifier
                            .fillMaxWidth()
                            .padding(horizontal = 8.dp, vertical = 6.dp),
                        verticalAlignment = Alignment.CenterVertically
                    ) {
                        if (pathStack.size > 1) {
                            IconButton(
                                onClick = { pathStack.removeAt(pathStack.lastIndex) },
                                modifier = Modifier.size(32.dp)
                            ) {
                                Icon(
                                    Icons.AutoMirrored.Filled.ArrowBack,
                                    contentDescription = "Up one folder",
                                    tint = DriftColors.InkBlack,
                                    modifier = Modifier.size(18.dp)
                                )
                            }
                            Spacer(Modifier.width(4.dp))
                        }
                        Text(
                            text = currentPathDisplay,
                            color = DriftColors.InkBlack,
                            fontFamily = FontFamily.Monospace,
                            fontSize = 11.sp,
                            fontWeight = FontWeight.SemiBold,
                            maxLines = 2,
                            overflow = TextOverflow.Ellipsis,
                            modifier = Modifier.weight(1f)
                        )
                        IconButton(
                            onClick = { showNewFolderInput = !showNewFolderInput },
                            modifier = Modifier.size(32.dp)
                        ) {
                            Icon(
                                Icons.Default.CreateNewFolder,
                                contentDescription = "New folder",
                                tint = DriftColors.BlueInk,
                                modifier = Modifier.size(20.dp)
                            )
                        }
                    }
                }

                // Inline + New Folder creation row
                if (showNewFolderInput) {
                    Row(
                        modifier = Modifier.fillMaxWidth(),
                        verticalAlignment = Alignment.CenterVertically,
                        horizontalArrangement = Arrangement.spacedBy(6.dp)
                    ) {
                        OutlinedTextField(
                            value = newFolderName,
                            onValueChange = { if (it.length <= 64) newFolderName = it },
                            placeholder = { Text("New project folder name", fontSize = 12.sp) },
                            singleLine = true,
                            colors = OutlinedTextFieldDefaults.colors(
                                focusedBorderColor = DriftColors.InkBlack,
                                unfocusedBorderColor = DriftColors.Hairline,
                                focusedTextColor = DriftColors.InkBlack,
                                unfocusedTextColor = DriftColors.InkBlack
                            ),
                            modifier = Modifier.weight(1f)
                        )
                        Button(
                            enabled = newFolderName.trim().isNotEmpty() && !isCreatingFolder,
                            onClick = { createAndEnterFolder(newFolderName) },
                            colors = ButtonDefaults.buttonColors(
                                containerColor = DriftColors.InkBlack,
                                contentColor = DriftColors.CanvasWhite
                            ),
                            shape = RoundedCornerShape(10.dp),
                            contentPadding = PaddingValues(horizontal = 12.dp, vertical = 0.dp),
                            modifier = Modifier.height(48.dp)
                        ) {
                            Text(
                                text = if (isCreatingFolder) "..." else "CREATE",
                                fontSize = 10.sp,
                                fontWeight = FontWeight.Bold
                            )
                        }
                    }
                }

                errorMessage?.let { err ->
                    Text(
                        text = err,
                        color = DriftColors.BlueInk,
                        fontSize = 12.sp,
                        lineHeight = 16.sp
                    )
                }

                // Folder list
                Box(
                    modifier = Modifier
                        .fillMaxWidth()
                        .heightIn(min = 180.dp, max = 300.dp)
                ) {
                    when {
                        isLoading -> {
                            Box(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .height(180.dp),
                                contentAlignment = Alignment.Center
                            ) {
                                CircularProgressIndicator(
                                    color = DriftColors.InkBlack,
                                    strokeWidth = 2.dp,
                                    modifier = Modifier.size(28.dp)
                                )
                            }
                        }

                        folders.isEmpty() -> {
                            Column(
                                modifier = Modifier
                                    .fillMaxWidth()
                                    .padding(vertical = 14.dp, horizontal = 4.dp),
                                verticalArrangement = Arrangement.spacedBy(8.dp),
                                horizontalAlignment = Alignment.CenterHorizontally
                            ) {
                                Text(
                                    text = if (currentFolder.id == GoogleDriveApiClient.ROOT_FOLDER_ID) {
                                        "Create a project folder in your Google Drive"
                                    } else {
                                        "Ready to sync into ${currentFolder.name}"
                                    },
                                    color = DriftColors.InkBlack,
                                    fontSize = 13.sp,
                                    fontWeight = FontWeight.Medium
                                )
                                Text(
                                    text = "For your privacy, Drift only accesses folders it creates (never your private files). You can move any Drift folder anywhere in Google Drive later.",
                                    color = DriftColors.InkBlack.copy(alpha = 0.58f),
                                    fontSize = 11.sp,
                                    lineHeight = 16.sp
                                )
                                if (currentFolder.id == GoogleDriveApiClient.ROOT_FOLDER_ID) {
                                    Button(
                                        enabled = !isCreatingFolder,
                                        onClick = { createAndEnterFolder(GoogleDriveApiClient.DEFAULT_PROJECT_FOLDER_NAME) },
                                        colors = ButtonDefaults.buttonColors(
                                            containerColor = DriftColors.BlueInk,
                                            contentColor = DriftColors.CanvasWhite
                                        ),
                                        shape = RoundedCornerShape(18.dp),
                                        contentPadding = PaddingValues(horizontal = 14.dp, vertical = 0.dp),
                                        modifier = Modifier.height(36.dp)
                                    ) {
                                        Text(
                                            text = if (isCreatingFolder) "CREATING..." else "+ CREATE \"Drift\" FOLDER",
                                            fontSize = 11.sp,
                                            fontWeight = FontWeight.Bold
                                        )
                                    }
                                }
                                OutlinedButton(
                                    onClick = { showNewFolderInput = true },
                                    border = BorderStroke(1.dp, DriftColors.Hairline),
                                    shape = RoundedCornerShape(18.dp)
                                ) {
                                    Text(
                                        text = "+ NEW CUSTOM FOLDER",
                                        color = DriftColors.InkBlack,
                                        fontSize = 11.sp,
                                        fontWeight = FontWeight.SemiBold
                                    )
                                }
                            }
                        }

                        else -> {
                            LazyColumn(modifier = Modifier.fillMaxWidth()) {
                                items(folders, key = { it.id }) { folder ->
                                    Row(
                                        modifier = Modifier
                                            .fillMaxWidth()
                                            .clickable { pathStack.add(folder) }
                                            .padding(vertical = 11.dp, horizontal = 4.dp),
                                        verticalAlignment = Alignment.CenterVertically
                                    ) {
                                        Icon(
                                            imageVector = if (folder.isSharedDrive) {
                                                Icons.Default.FolderShared
                                            } else {
                                                Icons.Default.Folder
                                            },
                                            contentDescription = null,
                                            tint = DriftColors.BlueInk,
                                            modifier = Modifier.size(20.dp)
                                        )
                                        Spacer(Modifier.width(10.dp))
                                        Text(
                                            text = folder.name,
                                            color = DriftColors.InkBlack,
                                            fontSize = 14.sp,
                                            maxLines = 1,
                                            overflow = TextOverflow.Ellipsis,
                                            modifier = Modifier.weight(1f)
                                        )
                                        Icon(
                                            imageVector = Icons.Default.ChevronRight,
                                            contentDescription = "Open folder",
                                            tint = DriftColors.InkBlack.copy(alpha = 0.4f),
                                            modifier = Modifier.size(18.dp)
                                        )
                                    }
                                    HorizontalDivider(color = DriftColors.Hairline, thickness = 0.5.dp)
                                }
                            }
                        }
                    }
                }
            }
        },
        confirmButton = {
            Button(
                onClick = { onFolderSelected(currentFolder.id, currentPathDisplay) },
                colors = ButtonDefaults.buttonColors(
                    containerColor = DriftColors.InkBlack,
                    contentColor = DriftColors.CanvasWhite
                ),
                shape = RoundedCornerShape(22.dp)
            ) {
                Text(
                    text = "USE THIS LOCATION",
                    fontSize = 11.sp,
                    fontWeight = FontWeight.Bold,
                    letterSpacing = 0.7.sp
                )
            }
        },
        dismissButton = {
            TextButton(onClick = onDismiss) {
                Text("CANCEL", color = DriftColors.InkBlack, fontSize = 11.sp)
            }
        }
    )
}
