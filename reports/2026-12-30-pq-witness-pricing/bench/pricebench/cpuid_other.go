// SPDX-License-Identifier: Apache-2.0
//go:build !amd64

package main

func x86SHA() bool     { return false }
func x86SHA512() bool  { return false }
func x86Brand() string { return "" }
