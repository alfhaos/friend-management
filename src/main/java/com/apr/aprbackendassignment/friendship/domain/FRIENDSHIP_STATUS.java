package com.apr.aprbackendassignment.friendship.domain;

/**
 * =====================================================
 * Class Name   : FRIENDSHIP_STATUS
 * Description  :
 *  - 친구 관계 상태를 정의하는 열거형 클래스
 *  - REQUESTED: 친구 요청 상태
 *  - ACCEPTED: 친구 수락 상태
 *  - REJECTED: 친구 거절 상태
 *
 * 주요 기능
 *  - 상태 코드를 통해 친구 관계의 생명주기를 표현
 * =====================================================
 */
public enum FRIENDSHIP_STATUS {

    REQUESTED,
    ACCEPTED,
    REJECTED;
}
