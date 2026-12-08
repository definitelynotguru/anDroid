package dev.parthd.protocol

data class AskUserQuestion(val index: Int, val question: String)
data class AskUserRequest(val requestId: String, val questions: List<AskUserQuestion>)
data class AskUserAnswer(val answers: List<String>)
data class PermissionOption(val value: String, val label: String)
data class PermissionRequest(val requestId: String, val options: List<PermissionOption>)
data class PermissionAnswer(val option: String)
data class Machine(val id: String, val name: String)
data class Workstream(val id: String, val title: String)
