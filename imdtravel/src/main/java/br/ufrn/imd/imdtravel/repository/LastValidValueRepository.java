package br.ufrn.imd.imdtravel.repository;

import org.springframework.data.jpa.repository.JpaRepository;

import br.ufrn.imd.imdtravel.domain.LastValidValue;

public interface LastValidValueRepository extends JpaRepository<LastValidValue, String> {
}
